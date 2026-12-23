# Implementation report

## Scope and preservation

Inspected the full source tree, Maven model, existing JPA entities/repositories/controllers/services/schedulers, PostgreSQL and Compose settings, the old smoke test, README, and `git status`. The pre-existing edits to `Bot.java`, `Creator.java`, and `User.java` were retained. Only `Bot.java` received a one-word annotation syntax fix (`name=`), required to compile the user's joined-inheritance change. No commit, push, Git author change, unrelated project edit, container removal, or volume deletion was made.

## Before and after

Before: a legacy `/tasks` API saved rows; three timers logged overdue tasks, incremented a retry counter independently of execution, marked them failed, and deleted failures. There was no delivery, atomic claim, lease, idempotency, durable attempt history, or bounded worker execution. README claimed Redis, which was absent.

After: PostgreSQL `jobs` are the authoritative queue. Submission persists a due time. A scheduled poller claims bounded due rows via `FOR UPDATE SKIP LOCKED` in a short transaction, records ownership and an attempt, and submits to a fixed bounded executor. Workers perform simulated delivery and conditionally persist completion or retry/dead-letter outcome. A separate recovery poller reclaims expired leases. Legacy task POST also queues a reminder. Failures remain inspectable.

## Files

Created: `Dockerfile`, `.dockerignore`, `INTERVIEW_GUIDE.md`, `IMPLEMENTATION_REPORT.md`, `postman_collection.json`, `scripts/load-test.ps1`, `src/main/resources/db/migration/V1__jobs.sql`, `V2__legacy_tasks.sql`, `src/main/java/com/karti/task_scheduler/jobs/JobStore.java`, `JobEngine.java`, `JobController.java`, `src/test/java/com/karti/task_scheduler/jobs/JobEngineTest.java`.

Modified: `.gitignore`, `pom.xml`, `README.md`, `docker-compose.yml`, `src/main/resources/application.properties`, `TaskSchedulerApplication.java`, `TaskService.java`, `Task.java`, `Bot.java` (annotation syntax only), `GlobalExceptionHandler.java`, `TaskNotFoundException.java`.

Removed: obsolete `ReminderScheduler.java`, `FailedScheduler.java`, `DeleteScheduler.java`, `ScheduleConfig.java`, and the original database-dependent context smoke test. The new unit test does not require a running PostgreSQL server.

## Engineering decisions

- Schema: V1 adds `jobs`, `job_attempts`, and `notification_deliveries`; V2 imports old tasks and joined user/bot rows when present. It preserves original records. Partial due/lease indexes and a status/type index target poll and list operations. Constraints validate status, attempt bounds, and RUNNING ownership.
- Claim: `JobStore.claim` uses Spring `@Transactional` with default READ COMMITTED. It selects `LIMIT ? FOR UPDATE SKIP LOCKED`, updates each row to RUNNING with a unique UUID claim token, worker ID and database-time lease, inserts an attempt, then commits. Handler execution starts after the method returns. Multiple instances share PostgreSQL locks.
- Executor: fixed `WORKERS=4`, `QUEUE_CAPACITY=16`, `BATCH_SIZE=10` by default. An atomic reservation count limits claims to available local slots. Rejection releases the token conditionally and decrements the attempt count. Polling and recovery are scheduled separately from worker threads. `SHUTDOWN_SECONDS` controls the worker wait (25 by default).
- Retry: attempt count rises on claim. Retryable failures use doubling delay from `RETRY_INITIAL_MS=1000` up to `RETRY_MAX_MS=60000`, with up to 25% jitter capped at the configured maximum. Calculation saturates before overflow. Permanent or exhausted jobs enter DEAD_LETTER. Manual retry resets attempts on the same job ID.
- Recovery: expired RUNNING rows are locked in bounded batches, moved to RETRY_WAIT or DEAD_LETTER, and their tokens removed. Outcome SQL checks status, token and lease expiry, so stale workers cannot overwrite new database state. No heartbeat is implemented; handlers are kept short, with slow-demo duration capped at 30 seconds. A stale worker can still perform an external effect.
- Idempotency: a unique optional `idempotency_key` protects logical submission; identical requests return the prior job, changed requests conflict. `notification_deliveries.job_id` makes the simulated database effect idempotent across attempts. This does not give exactly-once external delivery. A crash between an external effect and outcome write can cause duplicates.
- API: `/jobs` supports create, get, paginated filter, attempts, dead letters, cancel of eligible jobs, and manual dead-letter retry. `/tasks` remains. There is no authentication or ownership model; deploy only in a trusted development environment.
- Shutdown: stop claiming, shut down executor, wait `SHUTDOWN_SECONDS`, interrupt unfinished workers, then rely on lease recovery. A hard crash skips this grace period.

## Verification

Actual commands: `./mvnw.cmd clean verify -q` and, after the final Java changes, `./mvnw.cmd verify -q` on 2026-12-22, Java 25 runtime with Java 17 target. Result: **pass**, 2 unit tests, 0 failures/errors/skips. Tests cover bounded backoff arithmetic and invalid executor capacity. The original database-dependent smoke test initially failed because port 5431 had no PostgreSQL server; it was replaced with an isolated unit test. No automated database integration tests are present.

An isolated PostgreSQL 19 cluster was initialized under this repository's `target/isolated-pg` on port 55432; the existing server on port 5432 was not touched. Fresh Flyway V1/V2 migration succeeded. Manual API/database checks verified immediate completion (1 attempt), transient success (2 attempts), permanent DEAD_LETTER, legacy `/tasks` enqueue, same-key duplicate returning one job, paginated listing and dead-letter listing, and Actuator health UP. Two app instances against this database completed 20 slow jobs: 13 claims by one instance, 7 by the other, 0 duplicate delivery rows. A claimed worker was killed; its lease was explicitly expired in this isolated test database; the surviving instance recovered and completed the job on attempt 2 (one LEASE_EXPIRED and one COMPLETED attempt). This verifies recovery flow but not an actual 60-second expiry wait. Direct stale-token rejection was implemented and SQL-reviewed, but a separate live stale-worker completion test was not run.

The first 100-job load run finished all 100 and 20 concurrent duplicate submissions produced one ID, but its attempt timestamp included claim time and is not used for execution latency reporting. After recording actual worker start, a second run (`RunId=99e74f39a9e240a48c9ca27d8e0ac4bc`) finished 100/100, returned one ID for 20 duplicate submissions, and measured 1.49 completed jobs/s end-to-end, 37.50 ms average execution, 81.90 ms p95 execution, 641.84 ms average scheduling delay, 1135.82 ms p95 scheduling delay, and peak execution concurrency 4. This host was heavily loaded during the second run; these numbers are not production benchmarks. A separate direct-SQL batch of 50 two-second jobs observed 4 COMPLETED, 20 RUNNING, 26 PENDING and executor queue size 16 (configured cap) shortly after insertion; all 50 later completed. Manual cancellation, dead-letter retry, and invalid-payload tests passed (CANCELLED, DEAD_LETTER after retry, and HTTP 400). Final isolated database state: 278 COMPLETED, 3 DEAD_LETTER, 1 CANCELLED, and 0 duplicate simulated-delivery rows. At 107 rows, `EXPLAIN (ANALYZE, BUFFERS)` for the due query chose a sequential scan, removed 107 rows, returned 0, and executed in 0.045 ms. This dataset is too small to demonstrate index benefits.

Docker CLI responded, but `docker version` could not connect to `dockerDesktopLinuxEngine` because the named pipe was absent. Docker startup was therefore **not verified**. `scripts/load-test.ps1` and the Postman collection are reproducible inputs for later verification.

## Remaining risks and next checks

1. Run Flyway against a copy of an actual existing legacy database. Fresh migration passed, but prior Hibernate naming and joined-inheritance data were not tested against real user data.
2. Add PostgreSQL integration tests for concurrent claims, token fencing, lease recovery, constraints, idempotency, cancellation, filtering, and multiple app instances. H2 would not prove `SKIP LOCKED` behavior.
3. Repeat load and `EXPLAIN (ANALYZE, BUFFERS)` on a representative, less contended environment and larger dataset; current results establish behavior, not a performance target.
4. Add authentication/authorization before any untrusted access. Add heartbeat renewal and external idempotency contracts if handlers can exceed a lease or call real services.
5. Review legacy `/tasks`, `/user`, and `/bot` contracts against real existing data. The new job API has no per-user ownership, so multi-tenant use is unsupported.

## Run and study

For a fresh local stack: `docker compose up --build -d`, then `Invoke-RestMethod http://localhost:8081/actuator/health`. For Java against an existing PostgreSQL on port 5431: set `DB_URL`, `DB_USER`, `DB_PASSWORD`, then `./mvnw.cmd spring-boot:run`. Tests: `./mvnw.cmd clean verify`. Load script after startup: `./scripts/load-test.ps1`. Stop without deleting data: `docker compose down`. Study `V1__jobs.sql` → `JobStore.claim` → `JobEngine.poll/run` → `JobStore.fail/recover` → `JobController` → `INTERVIEW_GUIDE.md`.
