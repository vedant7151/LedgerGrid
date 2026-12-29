# LedgerGrid

**An event-driven payments sandbox with a tamper-evident, hash-chained ledger.**

LedgerGrid is a three-service Spring Boot system that moves money between accounts, records every completed transfer as an event on Kafka, and writes those events into an append-only ledger whose entries are linked by SHA-256 hashes. Editing, deleting, or reordering any ledger row—including its anomaly metadata—is detected by a single verification call that names the first broken entry.

It uses **Supabase PostgreSQL** with private schema-per-service isolation (`accounts`, `transactions`, `ledger`), **Redis** for read caching, **Apache Kafka (KRaft)** for decoupled ledger writes and dead-letter handling (plus an opt-in `OUTBOX_TRANSPORT=http` mode for broker-less cloud deploys), **Resilience4j** for fault tolerance, **Prometheus + Grafana** for observability, **OpenAPI / Swagger UI**, and a **React** console.

---

## Live Deployment

| Component | URL |
|---|---|
| **Frontend Console (Vercel)** | https://ledgergrid-five.vercel.app |
| **accounts-service (Render)** | https://ledgergrid-accounts.onrender.com |
| **transactions-service (Render)** | https://ledgergrid-transactions.onrender.com |
| **ledger-service (Render)** | https://ledgergrid-ledger.onrender.com |
| **Public Chain Audit** | https://ledgergrid-ledger.onrender.com/ledger/verify |

> **Stack in production:** Vercel (React + Vite) · Render (`singapore`, free tier, `SPRING_PROFILES_ACTIVE=prod`, `OUTBOX_TRANSPORT=http`) · Supabase PostgreSQL & Auth (`ES256` JWKS) · Upstash Redis (TLS) · optional Google Gemini enrichment. Free-tier Render services sleep after ~15 min idle, so the first request after sleep takes ~30–60s to wake.

<details>
<summary><strong>View screenshots</strong></summary>

<br />

#### Desktop console — audit strip, idempotent transfers & hash-chained ledger
![LedgerGrid Desktop Console](docs/screenshots/desktop-console.png)

#### Anomaly & risk report modal (live Gemini summary)
![LedgerGrid Anomaly and Risk Report](docs/screenshots/risk-report.png)

#### Mobile layout (390px responsive)
<p align="center">
  <img src="docs/screenshots/mobile-console.png" alt="LedgerGrid Mobile Console" width="320" />
</p>

</details>

<details>
<summary><strong>View AWS architecture screenshots (temporary <code>ap-south-1</code> deployment, terminated after verification)</strong></summary>

<br />

> Deployed briefly to **AWS (`ap-south-1` Mumbai)** using available AWS credits (`$0.00` out-of-pocket) to verify the containerized stack across managed AWS services, then **immediately terminated** so no ongoing charges accrue.

#### 1. Amazon ECS Fargate — Cluster Services (3 active, 1/1 running)
![AWS ECS Fargate Services](docs/screenshots/aws/01-ecs-services.png)

#### 2. Amazon ECS Fargate — Running Tasks across AZs (`ap-south-1a` / `ap-south-1b`)
![AWS ECS Running Tasks](docs/screenshots/aws/02-ecs-running-tasks.png)

#### 3. Amazon ECR — Private Container Repositories
![AWS ECR Repositories](docs/screenshots/aws/03-ecr-repositories.png)

#### 4. Amazon S3 — Static Website Hosting (`frontend/dist`)
![AWS S3 Static Website Bucket](docs/screenshots/aws/04-s3-static-site.png)

#### 5. Amazon CloudWatch — Centralized Log Groups (`/ecs/ledgergrid-*`)
![AWS CloudWatch Log Groups](docs/screenshots/aws/05-cloudwatch-logs.png)

#### 6. Amazon VPC — Resource Map (Custom VPC, 2 Public Subnets, Route Table, IGW)
![AWS VPC Resource Map](docs/screenshots/aws/06-vpc-resource-map.png)

#### 7. Security Group — Inbound Rules (TCP `8081`, `8082`, `8083`)
![AWS Security Group Rules](docs/screenshots/aws/07-security-group.png)

#### 8. AWS IAM — ECS Task Execution Role (`AmazonECSTaskExecutionRolePolicy`)
![AWS IAM Execution Role](docs/screenshots/aws/08-iam-exec-role.png)

</details>

---

## Highlights

- **Three independent services** sharing a Supabase PostgreSQL project via **private schema-per-service** isolation (`accounts`, `transactions`, `ledger`), with RLS enabled on every table: `accounts-service`, `transactions-service`, `ledger-service`.
- **Two-layer idempotency**: unique `Idempotency-Key` on transfers (concurrent losers return the winner's row without moving money) **plus** operation-level idempotency (`accounts.account_operations`) using deterministic keys (`<txnId>:debit`, `<txnId>:credit`, `<txnId>:refund`) so retries and compensating refunds can never apply twice.
- **Transactional outbox**: a transfer's `COMPLETED` status and its Kafka event commit in the same database transaction. A scheduled relay claims pending rows with `FOR UPDATE SKIP LOCKED`, publishes them to Kafka, and periodically cleans up acknowledged `SENT` rows.
- **Hash-chained ledger**: each entry stores `chain_index`, `previous_hash`, and `entry_hash` (`NOT NULL`). The SHA-256 hash covers business fields, category, `previous_hash`, `chain_index`, `isAnomalous`, and `anomalyReason`. `GET /ledger/verify` walks the chain in bounded pages (`500` rows/batch) and identifies the first invalid entry.
- **Compensation with a retry queue**: failed post-debit credits trigger an immediate idempotent refund (`<txnId>:refund`), queued into `compensation_queue` on failure and retried with exponential backoff via `FOR UPDATE SKIP LOCKED`. Exhausted items are marked `FAILED_PERMANENTLY` and exposed via an `ADMIN`-only endpoint.
- **Resilience & timeouts**: explicit HTTP connect/read timeouts (`2s`/`3s`), `409 Conflict` retries with jittered backoff for optimistic locks, Resilience4j `CircuitBreaker` + `Retry` on `AccountsClient` (ignoring business 4xx errors), and `10s` timeouts on Gemini API calls.
- **Dead-letter topic**: malformed keys **and** values (via `ErrorHandlingDeserializer` on both) or repeatedly failing records are routed to `transactions.DLT` instead of blocking the consumer.
- **Concurrency-safe chain appends**: a unique constraint on `chain_index` plus a bounded retry loop prevents two writers from sharing a chain position.
- **JWT auth + RBAC**: production end-user auth via **Supabase Auth (`ES256` JWKS)** reading roles strictly from `app_metadata.role`, plus shared-secret `HS256` JWTs for internal `SERVICE` calls across all three services (`ROLE_SERVICE`/`ROLE_ADMIN` on balance writes, `ROLE_ADMIN` on failed compensations). `dev` profile holds demo defaults (`show-sql: true`, fallback JWT secret, public Swagger/Actuator) while `prod` enables JSON logs, locks down Actuator/Swagger, and disables `/auth/login` and `/dev/**`. See [DEPLOYMENT.md](DEPLOYMENT.md) for the cloud deployment guide.
- **Observability & API docs**: Prometheus metrics (including pre-registered Redis cache metrics and Resilience4j circuit breaker state), a pre-provisioned Grafana dashboard (`uid: Prometheus`), custom Kafka health indicators, and Swagger UI (`/swagger-ui.html`) with JWT Bearer auth on every service.
- **Rule-based anomaly detection** with bounded history queries, an on-demand report (`GET /ledger/report`), and an optional Gemini-written narrative (fail-open).

---

## Architecture

```mermaid
flowchart LR
    UI["React console<br/>:5173"]
    ACC["accounts-service<br/>:8081"]
    TXN["transactions-service<br/>:8082"]
    LED["ledger-service<br/>:8083"]
    K[("Kafka<br/>transactions")]
    DLT[("Kafka<br/>transactions.DLT")]
    R[("Redis<br/>read cache")]
    SB[("Supabase PostgreSQL<br/>schemas: accounts / transactions / ledger")]
    OBS["Prometheus :9090<br/>Grafana :3000"]
    G["Gemini API<br/>(optional)"]

    UI -->|REST + JWT| TXN
    UI -->|REST + JWT| ACC
    UI -->|REST + JWT| LED
    TXN -->|1. currency check, debit / credit<br/>Resilience4j + idempotency keys| ACC
    TXN -->|2. outbox relay<br/>SKIP LOCKED| K
    K -->|3. consume| LED
    K -.->|poison records| DLT
    ACC --- R
    LED --- R
    ACC --- SB
    TXN --- SB
    LED --- SB
    LED -.->|categorize, report summary<br/>10s timeout, fail-open| G
    OBS -.->|scrape /actuator/prometheus| ACC
    OBS -.-> TXN
    OBS -.-> LED
```

### How a transfer flows

1. The client calls `POST /transactions` on `transactions-service` with an `Idempotency-Key` (blank keys are normalized to `null`).
2. `transactions-service` checks for an existing row with that key, verifies sender/receiver account currencies match (`400 Bad Request` on mismatch), and inserts a `PENDING` row. If another concurrent request wins the unique-key insert, the loser returns the winner's row immediately without moving money.
3. `transactions-service` calls `accounts-service` over REST (with a `SERVICE` JWT, Resilience4j circuit breaker + retry, and `409 Conflict` backoff retries): debit sender (`<txnId>:debit`), then credit receiver (`<txnId>:credit`). If the credit fails, it refunds the sender (`<txnId>:refund`) or queues the refund into `compensation_queue`.
4. On success, a single database transaction marks the transfer `COMPLETED` **and** inserts a `PENDING` `outbox_event` row.
5. `OutboxPublisher` claims pending rows with `FOR UPDATE SKIP LOCKED`, publishes them to the `transactions` Kafka topic, marks them `SENT` on broker ack, and hourly purges `SENT` rows older than 7 days.
6. `ledger-service` consumes the event (skipping duplicates by `transactionId`), categorizes it (Gemini or rule fallback), evaluates bounded anomaly rules, includes the anomaly fields in the SHA-256 hash, links to the chain tail, and saves.

The ledger is deliberately off the payment path: if `ledger-service` is down, transfers keep succeeding, events wait in Kafka, and the ledger catches up when it returns.

---

## Design decisions

| Concern | Approach | Why |
|---|---|---|
| Database isolation | Single Supabase PostgreSQL project, private schemas (`accounts`, `transactions`, `ledger`), RLS enabled, no Data API grants | Keeps service boundaries clean while using managed Postgres instead of a local DB container. |
| Atomic state + event | Transactional outbox (`outbox_event`, `FOR UPDATE SKIP LOCKED`, hourly `SENT` cleanup) | Eliminates the dual-write gap and stays safe across multiple `transactions-service` replicas. |
| Duplicate transfers & refunds | `OpenResult(txn, created)` on `transactions` + `accounts.account_operations` unique keys (`<txnId>:debit|credit|refund`) | Prevents concurrent double-charges and double-refunds after timeouts. |
| Currency integrity | Pre-debit `GET /accounts/{id}` currency check | Rejects cross-currency 1:1 transfers with `400 Bad Request`. |
| Concurrent balance updates | Optimistic locking (`@Version`) + bounded `409 Conflict` retries with jittered backoff | Prevents lost updates without holding row locks or failing transient races immediately. |
| Fault tolerance | Explicit HTTP (`2s`/`3s`) & Gemini (`10s`) timeouts + Resilience4j `CircuitBreaker` & `Retry` (ignores business 4xx) | Fails fast when `accounts-service` degrades without tripping on `422 Insufficient Funds`. |
| Tamper evidence | SHA-256 over entry content, category, `previous_hash`, `chain_index`, `isAnomalous`, `anomalyReason`; `NOT NULL` chain columns | Catches edits (including forged anomaly flags), deletions, and reordering; verified in paged batches (`500`/page). |
| Bad Kafka messages | `ErrorHandlingDeserializer` on both keys and values, `DefaultErrorHandler` with exponential backoff, `DeadLetterPublishingRecoverer` | Routes poison records to `transactions.DLT` without stalling the partition. |
| Schema ownership | Flyway `V1`–`V3` migrations per service (`default-schema` + `create-schemas: true` + `baseline-on-migrate: true`), Hibernate `validate` | Versioned SQL schemas; startup fails fast on entity/schema drift. |
| Read performance | Redis cache (5-min TTL, pre-declared `initialCacheNames`, `enableStatistics()`) + evicted on write | Fast reads and working `cache_gets_total` / `cache_evictions_total` metrics in Prometheus. |
| Auth & RBAC | Shared-secret HMAC JWT (`dev` fallback only in `application-dev.yml`), `ROLE_SERVICE`/`ROLE_ADMIN` on balance writes, `ROLE_ADMIN` on failed compensations | Least privilege across internal vs. user operations; non-dev refuses to start without `JWT_SECRET`. |
| AI enrichment | Google Gemini with `10s` timeout behind deterministic rule fallbacks | Core payment and ledger paths never depend on an external LLM. |

---

## Quick start

**Prerequisites:** Docker (with Compose), a Supabase PostgreSQL project (with schemas `accounts`, `transactions`, `ledger`), and Node.js 20.19+ (or 22.12+). Java 21 and Maven are only needed to run tests locally.

### 1. Configure `.env`

Create a gitignored `.env` file at the repo root with your Supabase credentials and optional Gemini key:

```env
DB_HOST=aws-0-ap-south-1.pooler.supabase.com   # or your direct db.<ref>.supabase.co host
DB_PORT=5432
DB_NAME=postgres
DB_USER=postgres.<project-ref>                 # or postgres for direct host
DB_PASSWORD=<your-supabase-db-password>

ACCOUNTS_DB_URL=jdbc:postgresql://<host>:5432/postgres?currentSchema=accounts&sslmode=require
TRANSACTIONS_DB_URL=jdbc:postgresql://<host>:5432/postgres?currentSchema=transactions&sslmode=require
LEDGER_DB_URL=jdbc:postgresql://<host>:5432/postgres?currentSchema=ledger&sslmode=require

JWT_SECRET=<32-plus-char-random-secret>
SPRING_PROFILES_ACTIVE=dev
HEALTH_SHOW_DETAILS=always

GEMINI_API_KEY=                                # optional; leave blank for rule-based fallbacks
LLM_MODEL=gemini-flash-lite-latest             # optional override
```

> Use Supabase's **Session pooler** (not Transaction pooler) if your network or Docker environment is IPv4-only, since Flyway and JPA prepared statements need session-level connections.

### 2. Start infrastructure, services, and UI

```bash
# Infrastructure (Kafka, Kafka UI, Redis, Prometheus, Grafana) + the 3 Spring Boot services
docker compose -f docker-compose.yml -f docker-compose.apps.yml up --build -d

# Start the web console
cd frontend
npm install
npm run dev
```

Open **http://localhost:5173** and sign in with a demo user:

| User | Password | Role |
|---|---|---|
| `admin` | `admin123` | ADMIN |
| `user` | `user123` | USER |

From the console you can create/list accounts, execute transfers, retry with the same idempotency key, view anomaly badges, open the **Report** modal (`1h`/`24h`/`7d`, with Gemini narrative when configured), and run **Verify Ledger Integrity**.

### Useful URLs

| What | URL |
|---|---|
| Web console | http://localhost:5173 |
| Swagger UI (accounts / transactions / ledger) | http://localhost:8081/swagger-ui.html · :8082 · :8083 |
| Grafana dashboard (`admin` / `admin`) | http://localhost:3000 |
| Prometheus | http://localhost:9090 |
| Kafka UI | http://localhost:8080 |

---

## API overview

All endpoints require `Authorization: Bearer <token>` unless listed under *Open endpoints*. Obtain a token from `POST /auth/login`.

| Service | Endpoint | Access | Description |
|---|---|---|---|
| transactions | `POST /auth/login` | Open | Exchange `{username, password}` for a JWT (1 hour). `@NotBlank` validated. |
| transactions | `POST /transactions` | Authenticated | Execute a transfer. Optional `Idempotency-Key` header. Rejects currency mismatches (`400`). |
| transactions | `GET /transactions/{id}` | Authenticated | Fetch a transaction and its status. |
| transactions | `GET /transactions/compensations/failed` | `ADMIN` | List `FAILED_PERMANENTLY` refund compensations. |
| accounts | `POST /accounts`, `GET /accounts`, `GET /accounts/{id}` | Authenticated | Create, list, and read accounts. |
| accounts | `POST /accounts/{id}/credit`, `/debit` | `SERVICE` or `ADMIN` | Idempotent balance operations (`Idempotency-Key` header). |
| ledger | `GET /ledger?page=0&size=100` | Authenticated | Ledger entries, newest first (max `size=500`; default page cached). |
| ledger | `GET /ledger/account/{id}?page=0&size=100` | Authenticated | Account ledger entries, newest first (max `size=500`; default page cached). |
| ledger | `GET /ledger/report?since=24h` | Authenticated | Aggregated report: totals, flagged entries, category breakdown, optional AI narrative. Invalid `since` normalizes to `24h`. |

**Open endpoints:** `/actuator/**`, `/swagger-ui.html`, `/swagger-ui/**`, `/v3/api-docs/**`, `GET /ledger/verify`, `POST /auth/login`, and `/dev/**` (active only when the `prod` profile is **not** enabled).

### Anomaly detection

Every ledger entry is evaluated by bounded, deterministic rules (`top 50` prior entries + `count` over the last 60s) and hashed with its flags:

- `AMOUNT_OUTLIER`: amount exceeds sender's rolling mean + 3 standard deviations (and > 2× mean), with cold-start floors for new/low-variance accounts.
- `FREQUENCY_SPIKE`: 5+ prior transfers from the same sender within 60 seconds.

`GET /ledger/report` summarizes flagged entries and, when `GEMINI_API_KEY` is configured, generates a 1–2 sentence executive narrative via Gemini (failing open if unset or timed out).

---

## Failure demo

`scripts/chaos-demo.sh` walks through a live failure and recovery against the running stack and Supabase:

1. Log in and run a normal transfer.
2. Stop `ledger-service`.
3. Run more transfers while it is down and print Kafka consumer lag.
4. Start `ledger-service` again and wait for the backlog to drain.
5. Edit one row in `ledger.ledger_entries` via `psql` (using `.env` `DB_HOST`/`DB_PASSWORD`) and call `/ledger/verify` to pinpoint the exact altered entry.

```bash
./scripts/chaos-demo.sh     # run from repo root with stack up and psql installed (Git Bash on Windows)
```

---

## Testing

- **Unit & slice tests** (run without Docker): cover transfer orchestration, concurrent idempotency loser skipping money movement, blank-key normalization, currency mismatch, `409` retries, operation-level idempotency & conflict handling, Resilience4j circuit breaker behavior, RBAC (`403` vs `200`), login validation, outbox publish & `SENT` cleanup, compensation retry, anomaly rules (bounded queries), hash chaining (including anomaly fields), period normalization, and security.
- **Testcontainers integration tests** (require Docker; use isolated ephemeral Postgres/Kafka/Redis so your live Supabase DB is never modified):
  - `CompensationQueueIntegrationTest`
  - `DeadLetterTopicIntegrationTest`
  - `LedgerChainConcurrencyTest`
  - `integration-tests/` (`TransferToLedgerIntegrationTest`: builds all 3 services with schema-per-service isolation on an ephemeral Postgres, runs login → transfer → Kafka → ledger → `/ledger/verify` → balance assertions).

```bash
# unit/slice tests (no Docker needed)
cd accounts-service && ./mvnw test
cd transactions-service && ./mvnw test -Dtest='!CompensationQueueIntegrationTest'
cd ledger-service && ./mvnw test -Dtest='!LedgerChainConcurrencyTest,!DeadLetterTopicIntegrationTest'

# frontend build & lint
cd frontend && npm run build && npm run lint

# full end-to-end test (requires Docker; builds the 3 service images)
cd integration-tests && mvn test
```

GitHub Actions (`.github/workflows/ci.yml`) builds and tests all three Java services **and** runs `npm ci && npm run build && npm run lint` for `frontend/`. (`integration-tests/` is run manually.)

---

## Observability

Each service exposes `/actuator/prometheus` and `/actuator/health` (with Postgres, Redis, and custom `KafkaHealthIndicator` checks; details controlled by `HEALTH_SHOW_DETAILS`). Prometheus scrapes all three services, and Grafana provisions the **LedgerGrid Overview** dashboard (bound via explicit `uid: Prometheus`) covering:

- transaction throughput by status (`COMPLETED` / `FAILED`),
- Kafka consumer lag,
- Redis cache hit ratio, hits/misses, and evictions (`cache_gets_total`, `cache_evictions_total`),
- ledger write latency.

Additional Micrometer metrics include `compensation.queued`, `compensation.retries`, `ledger.chain.retries`, and Resilience4j circuit breaker metrics (`resilience4j_circuitbreaker_*`).

---

## Repository structure

```text
.
├── accounts-service/        # Accounts, balances, optimistic locking, operation idempotency, RBAC, Swagger
├── transactions-service/    # Transfer orchestration, idempotency, Resilience4j, outbox, compensation, /auth/login
├── ledger-service/          # Kafka consumer, hash chain, paged verify, anomaly rules, reports, DLT, Gemini
├── frontend/                # React + TypeScript console (LedgerGrid)
├── integration-tests/       # End-to-end Testcontainers test (isolated ephemeral containers)
├── scripts/chaos-demo.sh    # Scripted failure/recovery/tamper demo (targets Supabase ledger schema)
├── prometheus/              # Scrape configuration
├── grafana/                 # Provisioned datasource (uid: Prometheus) and dashboard
├── .github/workflows/ci.yml # CI for all 3 Java services + frontend
├── docker-compose.yml       # Infrastructure: Kafka, Kafka UI, Redis, Prometheus, Grafana (no local Postgres)
└── docker-compose.apps.yml  # The three Spring Boot services wired to Supabase via .env
```

Flyway migrations live under each service's `src/main/resources/db/migration/` (`V1` baseline, `accounts` `V2__account_operations.sql`, `ledger` `V2__chain_not_null.sql` & `V3__query_indexes.sql`).

---

## Technology

Java 21 · Spring Boot 3.4 · Spring Data JPA · Spring Security (JWT + RBAC) · Spring Kafka · Resilience4j 2.2 · Springdoc OpenAPI 2.8 · Supabase PostgreSQL 17 · Flyway · Redis 7 · Apache Kafka 3.9 (KRaft) · Micrometer · Prometheus · Grafana · React 19 · TypeScript · Vite · Tailwind CSS 4 · Google Gemini API (optional) · Docker Compose · Testcontainers · GitHub Actions
