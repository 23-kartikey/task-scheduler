# Task Scheduler: technical study guide

## Explain the project

**30 seconds.** This is a Spring Boot service that stores jobs in PostgreSQL, claims due jobs with `FOR UPDATE SKIP LOCKED`, and runs them in a bounded thread pool. It records attempts, retries transient failures with persisted backoff, dead-letters permanent failures, and uses leases plus claim tokens to recover after crashes. Simulated deliveries are idempotent in the database.

**Two minutes.** An HTTP request inserts a PENDING job with a schedule and optional idempotency key. A poller selects a limited set of due rows in a short transaction, locks them with `SKIP LOCKED`, marks them RUNNING, assigns a UUID claim token and lease, records an attempt, and commits. It submits them to a fixed executor with a bounded queue. The handler performs a simulated database delivery. A conditional update completes the job only if the token is current and the lease has not expired. Failure instead writes RETRY_WAIT with an exponential delay, or DEAD_LETTER. Another scheduled pass recovers expired leases. This supports multiple app instances because PostgreSQL coordinates claims. It gives at-least-once attempts, not arbitrary exactly-once effects.

**Five minutes.** Walk through `JobController.create` validation and idempotency, `JobStore.claim` transaction, `JobEngine.poll` capacity calculation, `JobEngine.run` handler and failure decision, `JobStore.complete/fail` fencing, and `JobStore.recover`. Show `V1__jobs.sql` indexes and constraints, then `job_attempts` and `notification_deliveries`. Explain the original schedulers only logged tasks, incremented retries by timer, and deleted failed rows. Show a transient failure reaching completion and a permanent failure entering DEAD_LETTER. End with the missing production pieces: no auth, no heartbeat, no real delivery, no database integration run in this environment.

**Read in this order:** `V1__jobs.sql`, `JobStore.claim`, `JobEngine.poll`, `JobEngine.run`, `JobStore.fail`, `JobStore.recover`, `JobController`, `TaskService`, `application.properties`, then tests. This follows a job from submission to a terminal state.

## Implementation walkthrough

1. **Submission.** The old `TaskService` saved a task but no worker delivered it. `JobController.create` now validates a closed set of job types, payload length and slow-job duration, then inserts one durable row. An optional unique key prevents duplicate logical submission. `TaskService.saveTask` still accepts legacy reminders and also creates a REMINDER job. Insert is O(1) expected index work; the uniqueness index adds write cost. On a fresh database, Flyway creates legacy tables; on an existing one V2 imports tasks. To build this independently, start with schema constraints and one validated POST endpoint.
2. **Claim.** The old schedulers independently scanned overdue tasks and could race across instances. `JobStore.claim` locks at most `batch` due rows, assigns a token and lease, records attempts, and commits. READ COMMITTED plus row locks coordinates instances. Complexity is approximately O(log n + batch) with a selective due index, but actual plans are unmeasured. To recreate it, write the indexed query, put selection and updates in one transaction, and return only after commit.
3. **Execution and backpressure.** The old two-thread scheduled pool did no real work. `JobEngine` uses a fixed `ThreadPoolExecutor`, `ArrayBlockingQueue`, and `AtomicInteger` reservation count. Polling only claims free slots. Submission rejection releases a claim. Work runs outside the claim transaction. This caps local memory at O(workers + queue) jobs. Build it by sizing the executor, measuring outstanding slots, and testing saturation; never claim a huge batch and hope the executor accepts it.
4. **Retries.** The old retry counter rose with time, even without an execution attempt. The new count increments on claim. `JobStore.fail` persists RETRY_WAIT and database-relative next time. `JobEngine.backoff` doubles with saturation and random jitter. A permanent failure goes directly to DEAD_LETTER. Retry delay uses no sleeping worker. Implement by classifying exceptions, calculating bounded delay, and atomically updating status/attempt history.
5. **Recovery.** The original project had no ownership model. A RUNNING row now has worker, token, and expiry. `JobStore.recover` locks expired rows and returns them to RETRY_WAIT or DEAD_LETTER. Completion checks token and unexpired lease. A slow original worker may still perform an effect; the unique simulated-delivery row absorbs duplicates. To build this, add lease columns, a recovery query/index, and conditional outcome writes. This implementation has no heartbeat; use short handlers or extend it for long work.
6. **Operations.** `job_attempts` preserves attempt outcomes; `/jobs/dead-letter` filters terminal failures; POST retry resets attempts on the same job ID. Actuator gives counters, timers, gauges and DB health. The app stops claiming during shutdown and waits up to 25 seconds for workers. Recovery handles remaining leases. No endpoint interrupts RUNNING work.

## Java, concurrency, OS, and DBMS connections

`JobStore` encapsulates SQL; `JobEngine` orchestrates execution; `JobController` handles HTTP. Constructor injection supplies dependencies. This is ordinary OOP encapsulation and dependency injection. A handler switch is used because there are only five small types; a `JobHandler` interface and registry would be a reasonable Strategy pattern once handlers have independent dependencies. Checked database exceptions propagate to polling logs; demonstration permanent and retryable exceptions drive classification. `List<Job>` is a bounded claim batch; no concurrent collection is needed because `reserved` is atomic and the executor owns its queue.

`ThreadPoolExecutor` creates reusable JVM platform threads. A thread moves through new, runnable, blocked/waiting, and terminated states. `Runnable` executes a job; `Callable` would return a value, `Future` could track it, and `CompletableFuture` could compose async stages. This app does not need them because PostgreSQL holds durable results. A thread pool avoids unbounded thread creation and context-switch overhead. `ArrayBlockingQueue` enforces backpressure. Rejection uses `AbortPolicy`, caught by the poller. The atomic reservation count is shared mutable state; its atomic read/write operations provide visibility and ordering under the Java Memory Model. Executor submission also safely publishes the immutable record to the worker. `volatile` is used through `AtomicBoolean closing`; explicit `synchronized` or `ReentrantLock` is unnecessary for the queue. These Java primitives cannot coordinate separate JVMs; database row locks do that. A race remains possible between a lease expiry and an external side effect, so the handler must be idempotent. Busy waiting is avoided by scheduled polling.

A process has its own address space; threads share its heap. JVM threads here map to OS threads. The OS preemptively schedules them and may context switch between them. Round-robin and priority scheduling are OS algorithms, not application features. A critical section is the claim transaction; mutual exclusion comes from PostgreSQL row locks. A mutex or semaphore could coordinate threads in one process, but not distributed claims without another shared service. Deadlock needs circular waiting among held resources; this design locks ordered, bounded batches and keeps transactions short, though database deadlocks remain possible in broader transactions. `SKIP LOCKED` reduces waiting but can starve a frequently locked row. Livelock is repeated activity without progress; repeated contention or retry storms could resemble it. CPU-bound handlers should use about the number of cores; I/O-bound handlers can use more threads, limited by DB connections and latency. Threads consume stack and scheduler memory; unbounded pools risk exhaustion. Virtual memory makes each process address space possible but does not make memory free.

ACID: claim updates and attempt inserts commit atomically; durability keeps them after restart; isolation protects concurrent claimers. PostgreSQL READ COMMITTED sees fresh committed snapshots per statement. MVCC stores row versions, while `FOR UPDATE` takes a row lock; `SKIP LOCKED` omits currently locked rows. This is pessimistic locking. The UUID claim token is a form of optimistic fencing for outcome writes, though no JPA `@Version` is used. B-tree and partial indexes support due/expired selection; selectivity matters, and every index costs writes. `EXPLAIN ANALYZE` would verify plans on representative data. HikariCP provides connection pooling; worker count should not exceed useful DB capacity. A slow job runs outside a transaction to avoid prolonged locks and connection occupation.

HTTP is a request-response application protocol over TCP. A client POST can time out after the server commits, so retrying with an idempotency key avoids a duplicate submission. Network failure can also occur between database effect and completion; this is a partial failure. Database connections are pooled and may fail independently of HTTP. The system has no external service timeout policy because handlers only use the database; a real HTTP notification handler would need explicit connect/read timeouts and idempotency at the receiver.

In distributed terms, PostgreSQL is both durable queue and coordinator. More app instances can poll the same table. A lease allows recovery when an owner disappears; a token fences stale database updates. It does not stop a stale worker from calling an external service. Simulated delivery uses `job_id` uniqueness in PostgreSQL, giving one logical insert even if code executes twice. At-most-once would never retry an uncertain attempt and can lose work. At-least-once retries uncertain attempts and may duplicate effects. Exactly-once arbitrary external effects require a shared transaction or cooperating idempotent consumer; this app does not promise that. Exponential backoff and jitter spread retries to reduce amplification. Dead letters preserve failures for operators. PostgreSQL is a good fit for modest volumes and transactional integration; RabbitMQ or Kafka may be better for very high throughput, long retention, or inter-service streams.

## Project-specific interview questions and answers

1. **Why a database queue?** The existing app already requires PostgreSQL, so one durable store handles scheduling, attempts, and coordination without another service.
2. **Why not an in-memory queue?** A process restart would lose unpersisted jobs, and separate JVMs would not share state.
3. **What survives restart?** Jobs, schedules, attempts, errors, deliveries and leases are rows. Expired leases are recovered after restart.
4. **How do two instances avoid one claim?** Row locks serialize updates; `SKIP LOCKED` makes the second poller choose another row.
5. **What does `FOR UPDATE` do?** It locks selected row versions until transaction commit so another claimant cannot update them concurrently.
6. **Why `SKIP LOCKED`?** It avoids waiting on locked jobs and improves queue throughput under multiple pollers.
7. **Is ordering strict?** No. Locked early jobs can be skipped, so fairness can suffer under contention.
8. **What isolation level?** Spring's default PostgreSQL READ COMMITTED. The lock, not a serializable snapshot, prevents duplicate claims.
9. **What is MVCC?** PostgreSQL keeps row versions so readers can observe committed snapshots while writers update newer versions.
10. **Why execute outside the transaction?** A slow handler would hold locks and a connection, blocking claimers and recovery.
11. **Why not `synchronized`?** It is local to one JVM; separate app instances have separate monitors.
12. **What identifies an owner?** Worker ID plus a per-claim UUID token and an expiry timestamp.
13. **Why a unique token each claim?** Reusing only worker ID would let an old attempt update a later claim from the same worker.
14. **How does fencing work?** Outcome SQL checks RUNNING, token, and unexpired lease; stale attempts update zero rows.
15. **Does fencing prevent duplicate external calls?** No. A stale worker could call an external service before its completion update fails.
16. **What is a lease?** Temporary ownership until database time passes `lease_expires_at`; it is not a held row lock.
17. **How are leases recovered?** A scheduled short transaction locks expired RUNNING rows and moves them to RETRY_WAIT or DEAD_LETTER.
18. **What if the worker died after claim?** Its lease expires, and recovery makes another attempt eligible.
19. **What if it died after delivery?** A retry may execute; `notification_deliveries.job_id` prevents another logical insert.
20. **What if PostgreSQL is down?** Polling and outcome writes fail and log errors. Leases expire; work resumes after DB recovery.
21. **Why use database time for leases?** It avoids disagreement between JVM wall clocks during claim and recovery.
22. **Is there a heartbeat?** No. Demonstration handlers are capped below the default lease; long production jobs need renewal.
23. **What if execution outlasts the lease?** Recovery may start a second attempt. The first cannot mark completion after expiry.
24. **What is at-least-once here?** Eligible work can be retried after uncertain failure, so execution attempts may repeat.
25. **What is at-most-once?** An uncertain attempt is never retried, avoiding repeats but risking lost work.
26. **Is exactly-once guaranteed?** Only a single logical simulated DB delivery is protected by a unique key; arbitrary external effects are not.
27. **What is duplicate submission?** Two HTTP creates for one logical request; an idempotency key handles it.
28. **What is duplicate execution?** One persisted job runs more than once after failure or lease recovery; handler idempotency handles effects.
29. **What if the same key has different content?** `JobController` returns 409 rather than silently returning the old job.
30. **Why a database uniqueness constraint?** An application pre-check races under concurrent requests; the index is the final arbiter.
31. **Why a bounded queue?** It caps memory and outstanding claimed jobs while excess work remains in PostgreSQL.
32. **How many slots are claimed?** At most `workers + queue capacity - reserved`, further capped by batch size.
33. **What happens on executor rejection?** The claim is conditionally released to RETRY_WAIT and the attempt is marked REJECTED.
34. **Why fixed workers?** A predictable upper bound on threads and concurrent DB effects is easier to operate.
35. **How choose pool size?** Benchmark handler latency, CPU, and database pool limits; I/O work may tolerate more than core count.
36. **CPU-bound versus I/O-bound?** CPU jobs use cores continuously; DB delivery waits on I/O and can benefit from more concurrency.
37. **What is context switching?** The OS saves one thread's execution state and restores another; excessive threads add overhead.
38. **Why separate polling and workers?** Polling stays short and can keep discovering work while workers run handlers.
39. **What is a race condition here?** Two claimers or an old worker and recovery might act on one job; SQL locks and tokens resolve database state.
40. **What is the critical section?** The claim transaction, where eligibility and RUNNING ownership change atomically.
41. **What does `AtomicInteger` do?** It tracks local reserved executor capacity with visible atomic updates across threads.
42. **Why `AtomicBoolean`?** It publishes shutdown state to scheduled poll and recovery methods.
43. **What is happens-before?** Java's ordering guarantee that executor submission and atomic operations make prior writes visible to workers.
44. **Why no `Future`?** Durable results live in PostgreSQL; the poller does not wait for per-job return values.
45. **Could `CompletableFuture` help?** It could compose asynchronous handlers, but would add complexity without changing durable coordination.
46. **Why no `Thread.sleep` for retry?** Sleeping consumes a worker slot; persisted `next_attempt_at` frees it and survives restart.
47. **How does backoff work?** Delay doubles per claimed attempt until the maximum, then adds up to 25% jitter.
48. **Why jitter?** Simultaneous failures otherwise retry together and amplify downstream load.
49. **How is overflow avoided?** The loop saturates at the max before doubling a large long value.
50. **What is a retry storm?** Many failures retry at once, overloading the same dependency; backoff and jitter reduce it.
51. **Why not retry every exception?** Permanent validation or business errors will never succeed and waste capacity.
52. **When is a job dead-lettered?** On permanent failure, or after a retryable failure at its maximum attempts.
53. **What information remains?** Original job, last error, completion time, and each recorded attempt outcome.
54. **How does manual retry work?** POST retry changes DEAD_LETTER to PENDING and resets attempt count on the same job ID.
55. **Could retry duplicate delivery?** Yes, but simulated delivery's job ID primary key suppresses a second logical insert.
56. **Can a RUNNING job be cancelled?** No. The API cancels only PENDING or RETRY_WAIT; it cannot undo external work.
57. **How are old tasks migrated?** Flyway V2 copies existing task rows into jobs with `legacy_task_id` uniqueness.
58. **Why preserve old rows?** API compatibility and history; migration is additive and does not delete them.
59. **Why indexes on due rows?** A partial B-tree keeps selection focused on PENDING and RETRY_WAIT instead of all jobs.
60. **What is index selectivity?** The fraction of rows matching a predicate; a selective index saves scans.
61. **What is the index cost?** Inserts and status changes update index entries, increasing write and storage overhead.
62. **How prove query speed?** Run `EXPLAIN (ANALYZE, BUFFERS)` on representative PostgreSQL data. At 107 rows the due query used a sequential scan in 0.045 ms; larger data is needed to assess index benefit.
63. **What is a database deadlock?** Transactions wait cyclically for locks. Short ordered claims reduce but cannot eliminate all risk.
64. **What is starvation?** A repeatedly locked early job may be skipped indefinitely by busy pollers.
65. **What is connection pooling?** HikariCP reuses PostgreSQL connections; pool size must support pollers and workers.
66. **What happens on HTTP timeout after commit?** Client does not know outcome; repeat with the same idempotency key to retrieve the same job.
67. **What does graceful shutdown do?** Stop claims, stop submissions, and wait up to 25 seconds for active workers.
68. **How is a crash different?** There is no wait; leases eventually expire and recovery handles uncertain attempts.
69. **How scale to millions of jobs?** Measure plans first, tune selective indexes/batches, archive terminal rows, partition if needed, and consider broker migration.
70. **When choose Kafka or RabbitMQ?** When throughput, routing, fanout, retention, or cross-service decoupling exceeds the value of a simple transactional PostgreSQL queue.
71. **What is the security boundary?** No authentication or ownership enforcement exists; use only in a trusted development environment.
72. **What is the chief remaining reliability limit?** Manual PostgreSQL checks passed, but automated DB integration tests, heartbeat, and real delivery contracts remain necessary before production use.

## Live PowerShell demonstration

```powershell
docker compose up --build -d
$b='http://localhost:8081'
$ok=Invoke-RestMethod "$b/jobs" -Method Post -ContentType 'application/json' -Body '{"type":"NOTIFICATION","payload":"simulated success","idempotencyKey":"guide-1"}'
$future=(Get-Date).ToUniversalTime().AddMinutes(2).ToString('o')
$later=Invoke-RestMethod "$b/jobs" -Method Post -ContentType 'application/json' -Body (@{type='REMINDER';payload='later';scheduledAt=$future}|ConvertTo-Json)
$retry=Invoke-RestMethod "$b/jobs" -Method Post -ContentType 'application/json' -Body '{"type":"DEMO_TRANSIENT","payload":"retry"}'
$dead=Invoke-RestMethod "$b/jobs" -Method Post -ContentType 'application/json' -Body '{"type":"DEMO_PERMANENT","payload":"dead"}'
Invoke-RestMethod "$b/jobs/$($retry.id)/attempts"
Invoke-RestMethod "$b/jobs/dead-letter"
Invoke-RestMethod "$b/jobs" -Method Post -ContentType 'application/json' -Body '{"type":"NOTIFICATION","payload":"simulated success","idempotencyKey":"guide-1"}'
Invoke-RestMethod "$b/actuator/metrics/jobs.completed"
docker compose exec postgres psql -U postgres -d task_scheduler -c 'select status,count(*) from jobs group by status'
./mvnw.cmd clean verify
./scripts/load-test.ps1
```

For backpressure, set `WORKERS=1`, `QUEUE_CAPACITY=1`, submit 100 `DEMO_SLOW` jobs with payload `5000`, then watch `/actuator/metrics/jobs.executor.queued` and the PENDING count. For a crash demo, run two app instances with distinct ports against the same database, submit slow jobs, terminate one process forcibly, wait past `LEASE_SECONDS`, and inspect attempts. Use `DB_URL`, `SERVER_PORT`, and `./mvnw.cmd spring-boot:run` for the second instance. To show stale-token rejection directly, manually update an expired job with its old token in a test database and observe zero updated rows after recovery. Keep the lease longer than normal handler duration; lowering it for a demonstration may cause intentional duplicate attempts. On this host the final 100-job run completed at 1.49 jobs/s with peak worker concurrency 4; Docker Desktop's daemon was unavailable. See README for latency details.
