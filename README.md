# OBPM — Object-Oriented BPM Platform on Flowable OSS 8.0.0

An enterprise Object-Oriented Business Process Management (OO-BPM) platform built with **Java 21**, **Spring Boot 4.0.10**, **Flowable Open Source 8.0.0** (BPMN + CMMN + DMN + Event Registry), and **PostgreSQL 16** (Dual-Schema: `platform` + `flowable`).

## Architecture Highlights

- **Dual-Schema PostgreSQL**:
  - `platform`: Metadata (`class_def`), authoritative Write Model (`obj_instance` JSONB), Parent-Child Relations (`obj_relation`), Versioned Documents (`obj_document`), Delta Audit Trail (`audit_log`), Transactional Outbox (`outbox_event`), Flat CQRS Read Models (`idx_*`), RBAC/ABAC Policies (`access_policy`), Saved Filters (`worklist_saved_filter`), SLA Timers (`sla_instance`), Outbound Dispatch Hub (`webhook_subscription`, `outbound_dispatch`, `in_app_notification`), and Connector Hub (`connector_env_config`, `connector_deadletter`).
  - `flowable`: Runtime & history tables managed exclusively by Flowable 8 engines.
- **Engine Compatibility & Expression Layer (`platform-flowable`)**:
  - `EngineLifecycleAdapter` / `Flowable8LifecycleAdapter` decouples business services from engine internals.
  - `DynamicObjectELResolver` + `SafeObjectView` exposes `${obj}` as an immutable, null-safe Map/List projection supporting Flowable 8 lambda/stream expressions backed by `TxObjectCache` (zero redundant queries).
  - `ExecutionGuard` uses Java 21 `ScopedValue` to prevent re-entrancy loops between `ObjectService` / `ObjectRelationService` and Flowable.
- **Schema Governance & Migration**:
  - `SchemaMerger` & `SchemaValidatorService` (Draft 2020-12) support class inheritance (`LoanOrder` -> `WorkObject`), immutable published versions, dry-run sandbox validation, and controlled single/batch instance migration (`ObjectMigrationService`).
- **CQRS Outbox & Enterprise Worklist (`platform-exposer`)**:
  - `OutboxCoalescingBuffer` deduplicates per-transaction object mutations before commit.
  - `OutboxExposerWorker` claims batches via `FOR UPDATE SKIP LOCKED` on Java 21 Virtual Threads capped by `Semaphore`.
  - `AdvancedWorklistService` combines RBAC/ABAC SQL push-down (`SqlPolicyCompiler`), AND-narrowed `SavedFilterService`, urgency-prioritized sorting, and race-safe atomic **"Get Next Work"** across both BPMN and CMMN tasks.
- **Notification & Outbound Webhook Hub (`platform-core`)**:
  - Atomic Transactional Outbox (`OutboundDispatchService` + `OutboundDispatchWorker`) with W3C `traceparent` propagation, HMAC-SHA256 signing (`HmacSigner`), secret resolution (`SecretResolverPort`), exponential backoff, and dead-letter replay.
- **Resilience4j Connector Hub (`platform-connector`)**:
  - CircuitBreaker, Retry, Bulkhead, Idempotency-Key propagation, business vs technical error classification, and deduplicated deadletter replay.

## Gradle Multi-Module Structure

| Module | Responsibility |
| --- | --- |
| `platform-core` | Entities, SchemaMerger/Validator, ExecutionGuard, TxObjectCache, Delta Audit, RBAC/ABAC Policy AST, Document Storage Port, Outbound Dispatch Hub, SLA & Business Calendar |
| `platform-exposer` | Transactional Outbox Coalescing Buffer, Virtual Thread Exposer Worker, Flowable Event Listener, WorklistQueryService, SavedFilterService, AdvancedWorklistService |
| `platform-flowable` | EngineLifecycleAdapter, Flowable8LifecycleAdapter, DynamicObjectELResolver, SafeObjectView, ObjectService, ObjectMigrationService, ObjectRelationService, ObjectDocumentService |
| `platform-connector` | Resilience4j ConnectorHubService, encrypted per-environment config, deadletter persistence & replay |
| `platform-app` | Spring Boot 4 runnable app, REST API controllers, Flyway migrations, sample BPMN/CMMN models, Integration Tests |

## Quick Start

### PowerShell (Windows)

```powershell
# 1. Start local PostgreSQL 16 (Redis 7 / MinIO are optional, see "Runtime Dependencies")
docker compose up -d postgres

#    If port 5432 is already taken by another local PostgreSQL, use a free port:
#    $env:POSTGRES_PORT=5433; docker compose up -d postgres

# 2. Build and run tests (Java 21 required)
.\gradlew.bat test

# 3. Run the platform locally
.\gradlew.bat :platform-app:bootRun --args="--spring.profiles.active=local"

#    Point it at a non-default PostgreSQL port:
#    .\gradlew.bat :platform-app:bootRun --args="--spring.profiles.active=local `
#      --spring.datasource.url=jdbc:postgresql://localhost:5433/obpm"

# 4. Call the API
curl.exe -H "X-User-Id: tester-01" `
          -H "X-User-Roles: CREDIT_OFFICER" `
          -H "X-User-Attr-branchCode: HCM_01" `
          http://localhost:8080/api/v1/worklist/LoanOrder
```

### Bash / macOS / Linux

```bash
# 1. Start local PostgreSQL 16 (Redis 7 / MinIO are optional, see "Runtime Dependencies")
docker compose up -d postgres
#    Host ports are overridable when 5432 is already taken:
#    POSTGRES_PORT=5433 docker compose up -d postgres

# 2. Build and run tests (Java 21 required)
./gradlew test

# 3. Run the platform locally
./gradlew :platform-app:bootRun --args='--spring.profiles.active=local'

# 4. Call the API
curl -H "X-User-Id: tester-01" \
     -H "X-User-Roles: CREDIT_OFFICER" \
     -H "X-User-Attr-branchCode: HCM_01" \
     http://localhost:8080/api/v1/worklist/LoanOrder
```

> **Already have a PostgreSQL?** Skip the container and reuse your own instance. The defaults are
> `jdbc:postgresql://localhost:5432/obpm` with role `bpm_user` / password `bpm_password`; override
> them with `DB_URL`, `DB_USERNAME` and `DB_PASSWORD`:
>
> ```powershell
> $env:DB_URL = "jdbc:postgresql://localhost:5432/obpm"
> $env:DB_USERNAME = "bpm_user"
> $env:DB_PASSWORD = "bpm_password"
> ```
>
> The role needs `CONNECT` and `CREATE` on the database — Flyway creates the `platform` and
> `flowable` schemas itself.

> **Port 5432 already in use?** The application refuses to start with a clear message when
> PostgreSQL is unreachable. Pick another host port and tell the application about it:
>
> | Shell | Command |
> | --- | --- |
> | PowerShell | `$env:POSTGRES_PORT=5433; docker compose up -d postgres` |
> | Bash | `POSTGRES_PORT=5433 docker compose up -d postgres` |
>
> then run with `--spring.datasource.url=jdbc:postgresql://localhost:5433/obpm`.
> The check can be disabled with `--platform.datasource.precheck=false`.

> The application uses Java 21 preview features (`ScopedValue`), therefore `--enable-preview` is
> required. It is already wired into `bootRun` and into the Docker image entrypoint — add the flag
> manually when running `java -jar` yourself.

### Troubleshooting startup

The platform checks the database before it opens the first connection and reports what is wrong
instead of dying inside Flyway:

| Symptom | Meaning | Fix |
| --- | --- | --- |
| `PostgreSQL is not reachable at host:port` | Nothing is listening on that address. | `docker compose up -d postgres` (use `POSTGRES_PORT=5433` when 5432 is taken). |
| `rejected the credentials of role "bpm_user"` | A PostgreSQL server answered, but it is **not** the bundled database — the usual cause is another local PostgreSQL on port 5432. | Either reuse that server with the right credentials (`DB_USERNAME` / `DB_PASSWORD`), or start the bundled database on a free port and pass `--spring.datasource.url=jdbc:postgresql://localhost:5433/obpm`. |
| `does not know the database "obpm"` | The server is reachable but the database is missing. | Create it or point `DB_URL` at an existing database. |

Both messages are produced by `DataSourcePrecheck` / `DataSourceFailureAnalyzer` in
`platform-app/src/main/java/com/platform/bpm/app/diagnostics/`. The reachability check can be
switched off with `--platform.datasource.precheck=false`.

## Authentication & Identity

> **No web UI.** OBPM is a headless REST API — there is no HTML dashboard. Opening
> `http://localhost:8080/` in a browser returns a JSON **service index** that lists every route.
> That index and the actuator health endpoints are public; everything under `/api/**` needs the API
> key.

| Header | Meaning |
| --- | --- |
| `X-API-Key` | Shared secret authenticating the caller (`OBPM_API_KEY`). `Authorization: Bearer <key>` is accepted too. |
| `X-User-Id` | Subject of the caller (default `anonymous`). |
| `X-User-Roles` | Comma-separated roles (`CREDIT_OFFICER`, `SENIOR_APPROVER`, `ADMIN`, ...). |
| `X-User-Attr-<name>` | ABAC attributes, e.g. `X-User-Attr-branchCode`, `X-User-Attr-approvalLimit`. |

Identity headers are only trustworthy once the caller is authenticated, therefore
`ApiKeyAuthenticationFilter` rejects every `/api/**` call that does not carry the configured key.
When `OBPM_API_KEY` is empty the API stays open (handy for local development) and logs a warning on
every request. Actuator `health`/`info` remain public so Kubernetes probes keep working.

## Runtime Dependencies

| Dependency | Required? | Notes |
| --- | --- | --- |
| PostgreSQL 16 | **Yes** | Flyway owns the `platform` schema, Flowable owns the `flowable` schema. |
| Redis 7 | No | Provisioned by `docker-compose.yml` but not used by the platform yet, therefore its health indicator is disabled and its timeouts are capped at 2s. |
| MinIO | No | Reserved for an S3-compatible document storage adapter; the default adapter writes to `platform.storage.local-dir`. |

The outbox exposer and dispatch workers are enabled in every profile (including `local`), otherwise
the CQRS read models would never be populated and `/api/v1/worklist` would always be empty. Disable
them explicitly with `EXPOSER_WORKER_ENABLED=false` / `DISPATCH_WORKER_ENABLED=false`.

## Running next to other services (shared PostgreSQL / limited RAM)

The platform is designed to live next to other applications on the same machine and to share a
single PostgreSQL instance with them.

**Database footprint.** The `obpm` database ends up at roughly **13 MB** (16 platform tables +
43 Flowable tables). The DMN, IDM, EventRegistry and App engines are switched off in
`application.yml` because nothing in the code base uses them — that removes 19 tables and four
async executors. Flowable recreates them automatically if you ever re-enable an engine.

**Connection pool.** The default Hikari pool is deliberately small (`DB_POOL_MAX=20`,
`DB_POOL_MIN_IDLE=5`; the `local` profile uses 10 / 2) so the shared database is not flooded with
idle backends.

**Application RAM.** A capped heap is the single most effective knob:

| Command | Working set | Notes |
| --- | --- | --- |
| `java -jar platform-app.jar` | ~545 MB | JVM picks a default heap (1/4 of RAM). |
| `java -Xmx256m -jar platform-app.jar` | ~450 MB | Recommended for a shared machine. |

Run the packaged jar instead of `bootRun` when RAM matters — `bootRun` also keeps a Gradle daemon
alive (~380 MB with the heap cap configured in `gradle.properties`):

```powershell
# Build once
.\gradlew.bat :platform-app:bootJar

# Run with a capped heap - no Gradle daemon involved
java --enable-preview -Xmx256m -jar platform-app\build\libs\platform-app-1.0.0-SNAPSHOT.jar --spring.profiles.active=local
```

**PostgreSQL itself.** `docker stats` often reports several GiB for a PostgreSQL container. Most of
that is the kernel's *page cache* (`file` in `memory.stat`), which the kernel reclaims
automatically under memory pressure — it is not a leak. Check the real usage with:

```bash
docker exec <container> cat /sys/fs/cgroup/memory.stat | grep -E '^(anon|file|kernel|shmem) '
```

`anon` is what the PostgreSQL processes actually occupy; `file` is reclaimable cache.

## Configuration Reference

| Environment variable | Default | Description |
| --- | --- | --- |
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | `jdbc:postgresql://localhost:5432/obpm` / `bpm_user` / `bpm_password` | Datasource. |
| `DB_POOL_MAX` / `DB_POOL_MIN_IDLE` | `20` / `5` (`local`: `10` / `2`) | Hikari connection pool. |
| `TOMCAT_MAX_THREADS` / `TOMCAT_MIN_SPARE_THREADS` | `50` / `10` | Tomcat platform threads (request handling runs on virtual threads). |
| `DATASOURCE_PRECHECK` | `true` | Abort startup with an actionable message when PostgreSQL is unreachable. |
| `OBPM_API_KEY` | *(empty)* | Shared secret for the API. |
| `OBPM_API_KEY_HEADER` | `X-API-Key` | Header carrying the API key. |
| `SERVER_PORT` | `8080` | HTTP port. |
| `EXPOSER_WORKER_ENABLED` / `DISPATCH_WORKER_ENABLED` | `true` | Background workers. |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | Optional Redis. |
| `STORAGE_LOCAL_DIR` / `STORAGE_BUCKET` | `${java.io.tmpdir}/obpm-storage` / `obpm-documents` | Document storage. |

## Deployment

```bash
docker build -t obpm-platform:latest .
docker run -e DB_URL=jdbc:postgresql://host.docker.internal:5433/obpm -e OBPM_API_KEY=... -p 8080:8080 obpm-platform:latest
```

Kubernetes manifests live in `k8s/` (`base` + `overlays/dev`): the API pods run with
`FLYWAY_ENABLED=false` because schema migrations are executed by the dedicated `obpm-db-migration`
pre-deploy Job.
