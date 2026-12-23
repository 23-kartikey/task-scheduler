package com.karti.task_scheduler.jobs;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class JobEngine {
    private static final Logger log=LoggerFactory.getLogger(JobEngine.class);
    private final JobStore store;
    private final MeterRegistry metrics;
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean closing=new AtomicBoolean();
    private final AtomicInteger reserved=new AtomicInteger();
    private final int capacity,batch;
    private final long leaseMs,initialMs,maxMs;
    private final int shutdownSeconds;
    private final String worker=ManagementFactory.getRuntimeMXBean().getName()+"-"+UUID.randomUUID();
    public JobEngine(JobStore store,MeterRegistry metrics,@Value("${scheduler.workers}") int workers,
        @Value("${scheduler.queue-capacity}") int queue,@Value("${scheduler.batch-size}") int batch,
        @Value("${scheduler.lease-seconds}") long leaseSeconds,@Value("${scheduler.retry-initial-ms}") long initialMs,
        @Value("${scheduler.retry-max-ms}") long maxMs,@Value("${scheduler.shutdown-seconds}") int shutdownSeconds) {
        if(workers<1||queue<1||batch<1||leaseSeconds<1||initialMs<1||maxMs<initialMs||shutdownSeconds<1) throw new IllegalArgumentException("Invalid scheduler configuration");
        this.store=store;this.metrics=metrics;this.capacity=workers+queue;this.batch=batch;
        this.leaseMs=leaseSeconds*1000;this.initialMs=initialMs;this.maxMs=maxMs;this.shutdownSeconds=shutdownSeconds;
        this.executor=new ThreadPoolExecutor(workers,workers,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(queue),
            r->{Thread t=new Thread(r,"job-worker-"+UUID.randomUUID());return t;},new ThreadPoolExecutor.AbortPolicy());
        metrics.gauge("jobs.executor.active",executor,ThreadPoolExecutor::getActiveCount);
        metrics.gauge("jobs.executor.queued",executor,e->e.getQueue().size());
        metrics.gauge("jobs.executor.reserved",reserved,AtomicInteger::get);
    }
    @Scheduled(fixedDelayString="${scheduler.poll-ms}")
    public void poll() {
        if(closing.get()) return;
        int free=capacity-reserved.get();
        if(free<=0) return;
        try {
            for(JobStore.Job job:store.claim(Math.min(free,batch),worker,leaseMs/1000)) {
                reserved.incrementAndGet();metrics.counter("jobs.claimed").increment();
                try { executor.execute(()->run(job)); }
                catch(RuntimeException e) { reserved.decrementAndGet();store.release(job);metrics.counter("jobs.executor.rejected").increment();log.warn("Submission rejected job={}",job.id(),e); }
            }
        } catch(Exception e) { log.error("Poll failed worker={}",worker,e); }
    }
    private void run(JobStore.Job job) {
        long start=System.nanoTime();
        try {
            if(!store.start(job)) { log.warn("Stale job skipped before handler job={}",job.id());return; }
            log.info("Starting job={} type={} worker={} attempt={}",job.id(),job.type(),worker,job.attemptCount());
            metrics.timer("jobs.scheduling.delay").record(Math.max(0,Duration.between(job.nextAttemptAt(),Instant.now()).toNanos()),TimeUnit.NANOSECONDS);
            switch(job.type()) {
                case "REMINDER","NOTIFICATION" -> store.deliver(job.id(),job.payload());
                case "DEMO_TRANSIENT" -> { if(job.attemptCount()<2) throw new RetryableFailure("Demonstration transient failure"); store.deliver(job.id(),job.payload()); }
                case "DEMO_PERMANENT" -> throw new PermanentFailure("Demonstration permanent failure");
                case "DEMO_SLOW" -> { Thread.sleep(Math.min(Long.parseLong(job.payload()),leaseMs/2)); store.deliver(job.id(),"Slow job completed"); }
                default -> throw new PermanentFailure("Unknown job type");
            }
            if(store.complete(job)) { metrics.counter("jobs.completed").increment();log.info("Completed job={} worker={}",job.id(),worker); }
            else log.warn("Stale completion rejected job={} worker={}",job.id(),worker);
        } catch(Exception e) {
            boolean retryable=e instanceof RetryableFailure || e instanceof InterruptedException ||
                e instanceof org.springframework.dao.TransientDataAccessException ||
                e instanceof org.springframework.dao.DataAccessResourceFailureException;
            long delay=retryable?backoff(job.attemptCount()):0;
            if(store.fail(job,e.getClass().getSimpleName()+": "+e.getMessage(),retryable,delay)) {
                metrics.counter("jobs.failed").increment();
                metrics.counter(retryable&&job.attemptCount()<job.maxAttempts()?"jobs.retried":"jobs.dead_letter").increment();
                log.warn("Failed job={} worker={} retryable={} delayMs={}",job.id(),worker,retryable,delay,e);
            } else log.warn("Stale failure rejected job={}",job.id());
        } finally {
            metrics.timer("jobs.execution.duration").record(System.nanoTime()-start,TimeUnit.NANOSECONDS);
            reserved.decrementAndGet();
        }
    }
    long backoff(int attempt) {
        long delay=initialMs;
        for(int i=1;i<attempt && delay<maxMs;i++) delay=delay>maxMs/2?maxMs:delay*2;
        long base=Math.min(maxMs,delay);
        return Math.min(maxMs,base+java.util.concurrent.ThreadLocalRandom.current().nextLong(Math.max(1,base/4)));
    }
    @Scheduled(fixedDelayString="${scheduler.recovery-ms}")
    public void recover() {
        if(closing.get()) return;
        try { int n=store.recover(batch);if(n>0){metrics.counter("jobs.expired_leases").increment(n);metrics.counter("jobs.recovered").increment(n);log.warn("Recovered expired leases count={}",n);} }
        catch(Exception e){log.error("Lease recovery failed",e);}
    }
    @PreDestroy
    public void shutdown() {
        closing.set(true);executor.shutdown();
        try { if(!executor.awaitTermination(shutdownSeconds,TimeUnit.SECONDS)) executor.shutdownNow(); }
        catch(InterruptedException e){Thread.currentThread().interrupt();executor.shutdownNow();}
    }
    static class RetryableFailure extends RuntimeException { RetryableFailure(String s){super(s);} }
    static class PermanentFailure extends RuntimeException { PermanentFailure(String s){super(s);} }
}
