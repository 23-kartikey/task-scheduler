package com.karti.task_scheduler.jobs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/jobs")
public class JobController {
    private static final Set<String> TYPES=Set.of("REMINDER","NOTIFICATION","DEMO_TRANSIENT","DEMO_PERMANENT","DEMO_SLOW");
    private final JobStore store;
    private final MeterRegistry metrics;
    private final int defaults;
    public JobController(JobStore store,MeterRegistry metrics,@Value("${scheduler.max-attempts}") int defaults){this.store=store;this.metrics=metrics;this.defaults=defaults;}
    public record Create(@NotBlank String type,@NotBlank @Size(max=2000) String payload,Instant scheduledAt,
        @Min(1) @Max(20) Integer maxAttempts,@Size(max=200) String idempotencyKey) {}
    @PostMapping
    public ResponseEntity<?> create(@Valid @RequestBody Create request) throws Exception {
        if(!TYPES.contains(request.type())) return ResponseEntity.badRequest().body(Map.of("error","Unsupported job type"));
        if(request.type().equals("DEMO_SLOW")) {
            try { long ms=Long.parseLong(request.payload());if(ms<0||ms>30000) throw new NumberFormatException(); }
            catch(NumberFormatException e){return ResponseEntity.badRequest().body(Map.of("error","DEMO_SLOW payload must be milliseconds from 0 to 30000"));}
        }
        Instant when=(request.scheduledAt()==null?Instant.now():request.scheduledAt()).truncatedTo(ChronoUnit.MICROS);
        int max=request.maxAttempts()==null?defaults:request.maxAttempts();
        String canonical=request.type()+"\n"+request.payload()+"\n"+when+"\n"+max;
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        String key=request.idempotencyKey();
        JobStore.Job prior=key==null?null:store.byKey(key);
        if(prior!=null) {
            if(!same(prior,request,max))
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error","Idempotency key used with different request"));
            return ResponseEntity.ok(prior);
        }
        try { var created=store.insert(UUID.randomUUID(),request.type(),request.payload(),when,max,key,hash);metrics.counter("jobs.submitted").increment();return ResponseEntity.status(HttpStatus.CREATED).body(created); }
        catch(org.springframework.dao.DuplicateKeyException e){
            JobStore.Job concurrent=key==null?null:store.byKey(key);
            if(concurrent!=null && same(concurrent,request,max)) return ResponseEntity.ok(concurrent);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error","Idempotency key conflict"));
        }
    }
    private boolean same(JobStore.Job prior,Create request,int max) {
        return prior.type().equals(request.type())&&prior.payload().equals(request.payload())&&
            (request.scheduledAt()==null || prior.scheduledAt().equals(request.scheduledAt().truncatedTo(ChronoUnit.MICROS)))&&prior.maxAttempts()==max;
    }
    @GetMapping("/{id}") public ResponseEntity<?> get(@PathVariable UUID id){var job=store.get(id);return job==null?ResponseEntity.notFound().build():ResponseEntity.ok(job);}
    @GetMapping public Object list(@RequestParam(required=false) String status,@RequestParam(required=false) String type,
        @RequestParam(defaultValue="0") @Min(0) @Max(100000) int page,@RequestParam(defaultValue="20") @Min(1) @Max(100) int size){return store.list(status,type,size,page*size);}
    @GetMapping("/dead-letter") public Object dead(@RequestParam(defaultValue="0") @Min(0) @Max(100000) int page,@RequestParam(defaultValue="20") @Min(1) @Max(100) int size){return store.list("DEAD_LETTER",null,size,page*size);}
    @GetMapping("/{id}/attempts") public Object attempts(@PathVariable UUID id){return store.attempts(id);}
    @PostMapping("/{id}/cancel") public ResponseEntity<?> cancel(@PathVariable UUID id){return store.cancel(id)?ResponseEntity.ok(store.get(id)):ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error","Job is not eligible for cancellation"));}
    @PostMapping("/{id}/retry") public ResponseEntity<?> retry(@PathVariable UUID id){return store.retry(id)?ResponseEntity.ok(store.get(id)):ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error","Job is not dead-lettered"));}
}
