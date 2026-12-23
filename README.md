# PostgreSQL Task Scheduler

Spring Boot 4 / Java 17 job service. PostgreSQL stores the queue and all execution outcomes. A poller claims due rows; a bounded worker pool executes handlers. This replaces the original logging schedulers, which incremented counters and deleted failures without delivering reminders.

## Architecture

```mermaid
flowchart LR
 Client --> API[REST API] --> PG[(PostgreSQL)]
 Poller -->|FOR UPDATE SKIP LOCKED| PG
 Poller --> Pool[Bounded ThreadPoolExecutor]
 Pool --> Handler[Job handler switch]
 Handler --> PG
 Recovery -->|expired leases| PG
```

```mermaid
stateDiagram-v2
 [*] --> PENDING
 PENDING --> RUNNING: claim
 PENDING --> CANCELLED: cancel
 RUNNING --> COMPLETED: success
 RUNNING --> RETRY_WAIT: retryable failure or expired lease
 RUNNING --> DEAD_LETTER: permanent failure or exhausted attempts
 RETRY_WAIT --> RUNNING: claim
 RETRY_WAIT --> CANCELLED: cancel
 DEAD_LETTER --> PENDING: manual retry, reset attempts
```

```mermaid
sequenceDiagram
 participant P as Poller
 participant D as PostgreSQL
 participant W as Worker
 P->>D: BEGIN; SELECT due LIMIT n FOR UPDATE SKIP LOCKED
 D-->>P: row locks
 P->>D: UPDATE RUNNING, token, worker, lease; INSERT attempt; COMMIT
 P->>W: submit job
 W->>D: idempotent delivery INSERT ON CONFLICT DO NOTHING
 W->>D: conditional outcome UPDATE WHERE token and unexpired lease
```

```mermaid
sequenceDiagram
 participant W as Worker
 participant D as PostgreSQL
 W->>D: read claimed job snapshot
 W->>D: insert simulated delivery
 W->>D: complete if token still current
 D-->>W: updated row count 1 or 0
```

```mermaid
sequenceDiagram
 participant W as Worker
 participant D as PostgreSQL
 W->>D: handler throws
 W->>D: retryable? next_attempt_at = database time + exponential delay with jitter
 D-->>W: RETRY_WAIT or DEAD_LETTER
```

```mermaid
sequenceDiagram
 participant Old as Crashed or slow worker
 participant R as Recovery poller
 participant D as PostgreSQL
 R->>D: lock expired RUNNING rows SKIP LOCKED
 R->>D: RETRY_WAIT or DEAD_LETTER; clear token
 Old->>D: attempt completion with old token
 D-->>Old: zero rows updated
```

## Storage and concurrency

Flyway V1 adds `jobs`, `job_attempts`, `notification_deliveries`, and legacy tables if absent. V2 imports existing tasks and joined user/bot records without deleting originals. `jobs` uses a UUID primary key, type/payload, status, timestamps, attempts, worker, lease, claim token, idempotency key, and legacy task ID. Constraints reject invalid status and incomplete RUNNING ownership. Partial B-tree indexes target due and expired rows; a composite index supports filtering. These indexes reduce scans when selective but increase write cost. On the isolated PostgreSQL 19 test database at 107 rows, `EXPLAIN (ANALYZE, BUFFERS)` chose a sequential scan of `jobs` for the due query (107 rows removed, 0 returned, 0.045 ms execution). That is reasonable for this tiny table and does not prove index benefit at scale.

`JobStore.claim` uses a short READ COMMITTED transaction. `FOR UPDATE` locks candidate rows; `SKIP LOCKED` lets another instance skip them instead of waiting. PostgreSQL MVCC exposes committed versions. The worker executes after commit, so no row lock is held through a slow handler. A Java `synchronized` block coordinates only one JVM, not two app instances. SKIP LOCKED can favor newer rows under sustained contention; ordering is best effort, not strict fairness.

The executor has 4 threads and a queue of 16 by default. The poller claims at most the remaining capacity, bounded by the batch size. Rejected submissions are conditionally released. Its threads are OS scheduled JVM platform threads. Executor handoff establishes a happens-before relationship between submission and task execution. The atomic reservation count provides visibility between poller and workers. Jobs are I/O oriented because delivery writes PostgreSQL. The queue is bounded to prevent memory growth; unclaimed work remains durable in PostgreSQL. The system uses `Runnable` tasks, not `Callable`, `Future`, or `CompletableFuture` for orchestration.

Attempts increment on claim. A retryable failure waits in PostgreSQL until `next_attempt_at`; no worker sleeps for backoff. Delay doubles from `RETRY_INITIAL_MS` up to `RETRY_MAX_MS`, with up to 25% random jitter. Arithmetic saturates before overflow. Permanent failures and exhausted attempts enter DEAD_LETTER. Manual retry resets the attempt counter on the same job ID. Operators should inspect `/jobs/{id}/attempts` and `lastError`, correct the cause, then retry.

The lease is a time limited ownership claim, not a permanent lock. Recovery changes expired RUNNING jobs and removes the token. An old worker can still finish its external action, but its conditional completion is rejected. This permits duplicate execution attempts. The simulated `notification_deliveries` table has `job_id` as its primary key, so repeat inserts make one logical database delivery. This is scoped idempotency, not general exactly-once execution. A real external API call can succeed and then the app can crash before recording completion. Its consumer needs its own idempotency key. Duplicate submission is separately prevented by a unique `idempotency_key`; reuse with different type, payload, schedule, or attempts returns 409 (when an immediate request omits schedule, the original schedule is reused for comparison).

This service provides at-least-once attempts while the database and poller recover; it does not guarantee exactly-once external effects. At-most-once would avoid retries but lose jobs after crashes. No heartbeat is implemented: handlers are deliberately short, and `DEMO_SLOW` is limited to 30 seconds, below the default 60 second lease. Configure `LEASE_SECONDS` above the longest expected execution time. A timed out worker may run concurrently with recovery. A production handler with longer or unpredictable duration needs heartbeat renewal and external fencing.

## API

| Method | Path | Purpose |
|---|---|---|
| POST | `/jobs` | Create immediate or future job; 201, or 200 for same idempotency key |
| GET | `/jobs/{id}` | Read job |
| GET | `/jobs?page=0&size=20&status=PENDING&type=REMINDER` | Filter and paginate (max 100) |
| GET | `/jobs/dead-letter` | Failed jobs |
| GET | `/jobs/{id}/attempts` | Attempt history |
| POST | `/jobs/{id}/cancel` | Cancel PENDING or RETRY_WAIT only |
| POST | `/jobs/{id}/retry` | Retry DEAD_LETTER, resetting attempts |
| POST/GET/PUT | `/tasks`, `/tasks/{id}` | Legacy reminder CRUD; POST also queues a reminder |

```powershell
$base = 'http://localhost:8081'
$job = Invoke-RestMethod "$base/jobs" -Method Post -ContentType 'application/json' -Body '{"type":"NOTIFICATION","payload":"simulated hello","idempotencyKey":"demo-1"}'
Invoke-RestMethod "$base/jobs/$($job.id)"
Invoke-RestMethod "$base/jobs/$($job.id)/attempts"
$future = (Get-Date).ToUniversalTime().AddMinutes(5).ToString('o')
Invoke-RestMethod "$base/jobs" -Method Post -ContentType 'application/json' -Body (@{type='REMINDER';payload='Call Alice';scheduledAt=$future}|ConvertTo-Json)
```

Handlers: REMINDER and NOTIFICATION write a **simulated** database delivery; DEMO_TRANSIENT fails its first attempt then succeeds; DEMO_PERMANENT dead-letters immediately; DEMO_SLOW sleeps for a validated number of milliseconds (0–30000) for queue demos. Add a new validated type and handler branch in `JobController`/`JobEngine`; do not accept arbitrary code or shell commands. No real email or notification service is connected.

## Run

Set `DB_USER` and `DB_PASSWORD` in the environment or `.env`; defaults are for local demos only. Check that ports 5431 and 8081 are available before starting. Docker Compose uses internal hostname `postgres`, a persistent named volume, readiness health checks, and an application health check.

```powershell
docker compose up --build -d
docker compose ps
Invoke-RestMethod http://localhost:8081/actuator/health
```

For local Java with a running PostgreSQL on port 5431: `./mvnw.cmd spring-boot:run`. Set `DB_URL` if using another port. Run unit tests and package with `./mvnw.cmd clean verify`. `docker compose down` stops containers while retaining the named volume. Do not use `down -v` with data you want to keep.

Variables: `DB_URL`, `DB_USER`, `DB_PASSWORD`, `SERVER_PORT`, `POLL_MS`, `RECOVERY_MS`, `BATCH_SIZE`, `WORKERS`, `QUEUE_CAPACITY`, `LEASE_SECONDS`, `MAX_ATTEMPTS`, `RETRY_INITIAL_MS`, `RETRY_MAX_MS`, `SHUTDOWN_SECONDS`, `SHUTDOWN_TIMEOUT`, `DB_PORT`, `APP_PORT`.

Actuator exposes `/actuator/health`, `/actuator/metrics`, and `/actuator/prometheus`. Counters include submitted, claimed, completed, failed, retried, dead-lettered, expired leases, recovered, and rejected jobs; gauges include executor active, queued, and reserved; timers include execution duration and scheduling delay. Health includes database connectivity. Metrics avoid job ID labels. Rising queue depth with growing scheduling delay indicates insufficient capacity; rising retries may indicate a downstream issue. The poller stops claiming during graceful shutdown and waits up to `SHUTDOWN_SECONDS` (25 by default) for workers; unfinished claims recover after lease expiry. A hard crash skips the wait.

## Verification and limits

`./mvnw.cmd verify -q` passed on Java 25 with Java 17 target and 2 unit tests. A separate PostgreSQL 19 cluster under `target/isolated-pg` verified fresh Flyway migration, immediate completion, two-attempt transient success, permanent dead-letter, legacy reminder enqueue, duplicate submission, listing, and health. Two app instances completed 20 slow jobs (13 and 7 claims) with zero duplicate simulated-delivery rows. Killing one owner and expiring its lease in the isolated database led to completion on attempt 2 (one LEASE_EXPIRED and one COMPLETED attempt).

The load script submitted 100 notifications: all 100 completed; 20 concurrent duplicate submissions returned one ID. A corrected run on worker-start timestamp code (`RunId=99e74f39a9e240a48c9ca27d8e0ac4bc`) measured **1.49 jobs/s end-to-end**, 37.50 ms average execution, 81.90 ms p95 execution, 641.84 ms average scheduling delay, 1135.82 ms p95 scheduling delay, and peak measured worker concurrency 4. The host was under heavy load, so these are local observations, not production throughput claims. A separate 50-job slow-work batch observed 20 RUNNING, 26 PENDING, 4 COMPLETED, and executor queue size 16 (the configured cap) shortly after submission; all 50 later completed. Manual cancellation, dead-letter retry and invalid-payload checks returned CANCELLED, DEAD_LETTER after retry, and HTTP 400 respectively. Final isolated database state after these checks: 278 COMPLETED, 3 DEAD_LETTER, 1 CANCELLED, 0 duplicate simulated deliveries. Docker Desktop remained unavailable; Compose startup was not verified. No automated PostgreSQL integration tests are present yet. The service has no authentication or per-user ownership enforcement: run only in a trusted development environment. Legacy task APIs are unpaginated and permit direct completion. Retry classification is a small demonstration policy, and simulated delivery is the only side effect. A dedicated broker becomes appropriate for much higher throughput, complex routing, or cross-service events; PostgreSQL keeps this small system operationally simple.
