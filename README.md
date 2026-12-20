# Event Booking System — Backend API (Java + Spring Boot)

A production-oriented backend API for an **Event Booking System** built with **Java 17**, **Spring Boot 3.5.7**, **Spring Data JPA**, **Spring Security (stateless JWT + RBAC)**, a **DB-backed transactional outbox job queue**, and **real email delivery** (Resend HTTPS API, custom SMTP, or auto-provisioned Ethereal SMTP test inbox).

---

## Table of Contents

1. [Architecture Overview](#architecture-overview)
2. [Key Design Decisions](#key-design-decisions)
3. [Data Model](#data-model)
4. [Role-Based Access Control (RBAC)](#role-based-access-control-rbac)
5. [API Reference](#api-reference)
6. [Background Tasks & Real Email Delivery](#background-tasks--real-email-delivery)
7. [Performance & Stress Test Results](#performance--stress-test-results)
8. [Running Locally](#running-locally)
9. [Running Tests](#running-tests)
10. [Deploying to Render](#deploying-to-render)
11. [Scaling & Production Roadmap](#scaling--production-roadmap)

---

## Architecture Overview

```mermaid
flowchart LR
    C[Customers] --> API[Spring Boot REST API<br/>Tomcat + JWT Security]
    O[Event Organizers] --> API
    API -->|ACID Transaction:<br/>Atomic Seat Update +<br/>Booking + Outbox Job| DB[(PostgreSQL / H2)]
    W[JobWorkerService<br/>Scheduled Poller +<br/>Bounded ThreadPoolExecutor] -->|Claim PENDING job<br/>Recover stale locks| DB
    W -->|Real MIME / HTTPS| E[EmailService]
    E --> R[Resend API]
    E --> S[Custom SMTP<br/>Gmail / Brevo / Mailtrap]
    E --> ET[Ethereal Real SMTP<br/>Auto-provisioned]
    W -->|Persist SENT / FAILED<br/>audit log| DB
```

**Core Guarantees:**
- **Strict RBAC + Ownership:** Organizers manage *only their own* events; customers book, view, and cancel *only their own* bookings.
- **Zero Overselling under Concurrency:** Verified up to **2,000 simultaneous buyers** racing for **100 seats** (`100` confirmed, `0` oversold, `0` HTTP 5xx errors).
- **Zero Lost Background Tasks:** Confirmation and event-update notification jobs are inserted in the **same ACID database transaction** as the booking/update (`Propagation.MANDATORY`).
- **Real Email Delivery:** Every job performs real SMTP or HTTPS API delivery (no console-only mocks) and records an auditable row in `email_delivery_logs`.

---

## Key Design Decisions

| Decision | Choice | Why (and Alternatives Rejected) |
|---|---|---|
| **Runtime & Framework** | Java 17 + Spring Boot 3.5.7 | Strong typing, mature `@Transactional` & Spring Security RBAC, tunable Tomcat/HikariCP pools, single-JAR Docker deployment. |
| **Database** | Dual-profile: **H2** (local/test/stress in `MODE=PostgreSQL`) + **PostgreSQL** (`prod` on Render) | Zero-setup local development and reproducible CI/stress runs while targeting managed PostgreSQL in production. |
| **Authentication** | Stateless JWT (HS256, `jjwt` 0.13.0) + BCrypt (cost 10) | Horizontally scalable with no server-side session store. Password hashes use BCrypt; email lookups are normalized to lowercase. |
| **Concurrency Control (Zero Overselling)** | Atomic conditional SQL `UPDATE` (`SET available_seats = available_seats - :seats WHERE id = :id AND status = 'PUBLISHED' AND available_seats >= :seats`) | Single database round-trip with no retry storms (unlike optimistic `@Version` under flash-sale contention) and no long-held `SELECT ... FOR UPDATE` locks. |
| **Idempotency** | Optional `Idempotency-Key` header or `idempotencyKey` field, backed by `UNIQUE (customer_id, idempotency_key)` | Prevents duplicate bookings and double seat decrements when clients retry timed-out requests. |
| **Job Queue Mechanism** | Persistent **Transactional Outbox** (`background_jobs` table) + scheduled worker + bounded `ThreadPoolExecutor` | Unlike `@Async` or in-memory queues, jobs survive JVM crashes/restarts. Avoids running Redis/RabbitMQ on free-tier deployments while providing atomic claiming, stale-lock recovery, exponential backoff (`5s × 2^(attempt-1)` capped at `30m`), and `DEAD_LETTER` tracking. |
| **Event Update Fan-Out** | **One job per distinct booked customer** (`dedup_key = event-update:{eventId}:seq:{seq}:user:{userId}`) | If one customer's email fails or bounces, other customers still receive their update notification immediately and cleanly. |
| **Email Audit Trail** | Separate `email_delivery_logs` table | Stores `provider`, `provider_message_id`, `preview_url`, `status` (`SENT`/`FAILED`), `error_message`, and `sent_at` for customer/organizer inspection via API. |
| **Email Provider Abstraction** | 3-mode `EmailService`: `resend` (JDK `HttpClient`), `smtp` (`JavaMailSender`), `ethereal` (auto-provisioned real SMTP) | Works with zero API keys during evaluation (`ethereal`), and switches to production inbox delivery (`resend` or `smtp`) via env vars without code changes. |
| **No DB Transaction Across Network I/O** | `JobWorkerService.processClaimedJob` runs `emailService.send()` *outside* `TransactionTemplate` | Prevents slow SMTP/HTTPS calls from holding HikariCP database connections and starving booking requests. |
| **Event Seat Capacity Updates** | Rejects reducing `totalSeats` below confirmed booked seats (`409 CAPACITY_BELOW_BOOKED`) | Protects existing customers' confirmed tickets and keeps seat invariants intact. |
| **Monetary Representation** | Integer `priceCents` / `totalAmountCents` (`long`) with `Math.multiplyExact` | Avoids floating-point rounding bugs and guards against integer overflow. |
| **Deployment Target** | Render (`Dockerfile` + `render.yaml` Blueprint) | Supports persistent Spring Boot Docker container + managed PostgreSQL + background scheduling in one service (unlike serverless platforms such as Vercel/Netlify which suspend background workers). |

---

## Data Model

```mermaid
erDiagram
    USERS ||--o{ EVENTS : organizes
    USERS ||--o{ BOOKINGS : places
    EVENTS ||--o{ BOOKINGS : has
    EVENTS ||--o{ BACKGROUND_JOBS : triggers
    BOOKINGS ||--o{ BACKGROUND_JOBS : triggers
    BACKGROUND_JOBS ||--o{ EMAIL_DELIVERY_LOGS : produces

    USERS {
        uuid id PK
        string name
        string email UK
        string password_hash
        enum role "ORGANIZER | CUSTOMER"
        timestamp created_at
    }
    EVENTS {
        uuid id PK
        uuid organizer_id FK
        string title
        text description
        string venue
        timestamp start_time
        timestamp end_time
        long price_cents
        int total_seats
        int available_seats
        enum status "PUBLISHED | CANCELLED"
        int update_sequence
        timestamp created_at
        timestamp updated_at
    }
    BOOKINGS {
        uuid id PK
        string booking_reference UK
        uuid event_id FK
        uuid customer_id FK
        int seats
        long total_amount_cents
        enum status "CONFIRMED | CANCELLED"
        string idempotency_key "unique per customer"
        timestamp created_at
        timestamp updated_at
    }
    BACKGROUND_JOBS {
        uuid id PK
        enum job_type
        string dedup_key UK
        uuid event_id
        uuid booking_id
        string recipient_email
        text payload_json
        enum status "PENDING | PROCESSING | COMPLETED | DEAD_LETTER"
        int attempts
        int max_attempts
        timestamp next_run_at
        string locked_by
        timestamp locked_at
        text last_error
    }
    EMAIL_DELIVERY_LOGS {
        uuid id PK
        uuid job_id
        enum job_type
        uuid event_id
        uuid booking_id
        string recipient_email
        string subject
        string provider
        string provider_message_id
        string preview_url
        enum status "SENT | FAILED"
        text error_message
        timestamp sent_at
    }
```

**Important Indexes:**
- `users(email)` UNIQUE
- `events(organizer_id)`, `events(status, start_time)`, `events(venue)`
- `bookings(booking_reference)` UNIQUE, `bookings(customer_id, idempotency_key)` UNIQUE, `bookings(event_id, status)`, `bookings(customer_id)`
- `background_jobs(dedup_key)` UNIQUE, `background_jobs(status, next_run_at)`

---

## Role-Based Access Control (RBAC)

Authorization is enforced at **three layers**:
1. HTTP filter rules in [SecurityConfig.java](src/main/java/com/eventbooking/security/SecurityConfig.java)
2. Method security (`@PreAuthorize("hasRole(...)")`) on controllers
3. **Resource ownership checks** in services (e.g., Organizer A gets `403` when touching Organizer B's event; Customer A gets `403` when reading/cancelling Customer B's booking).

| Endpoint | Public | `CUSTOMER` | `ORGANIZER` | Ownership Check |
|---|:---:|:---:|:---:|---|
| `GET /api/health` | Allow | Allow | Allow | — |
| `POST /api/auth/register` | Allow | Allow | Allow | — |
| `POST /api/auth/login` | Allow | Allow | Allow | — |
| `GET /api/auth/me` | `401` | Allow | Allow | Self |
| `GET /api/events` | Allow | Allow | Allow | — |
| `GET /api/events/{eventId}` | Allow | Allow | Allow | — |
| `POST /api/events` | `401` | `403` | Allow | Sets caller as owner |
| `PUT / PATCH /api/events/{eventId}` | `401` | `403` | Allow | Owning organizer only |
| `POST /api/events/{eventId}/cancel` | `401` | `403` | Allow | Owning organizer only |
| `GET /api/organizer/events` | `401` | `403` | Allow | Caller's events only |
| `GET /api/events/{eventId}/bookings` | `401` | `403` | Allow | Owning organizer only |
| `GET /api/events/{eventId}/jobs` | `401` | `403` | Allow | Owning organizer only |
| `GET /api/events/{eventId}/email-logs` | `401` | `403` | Allow | Owning organizer only |
| `GET /api/jobs/stats` | `401` | `403` | Allow | — |
| `POST /api/events/{eventId}/bookings` | `401` | Allow | `403` | Sets caller as customer |
| `GET /api/bookings` | `401` | Allow | `403` | Caller's bookings only |
| `GET /api/bookings/{bookingId}` | `401` | Allow | `403` | Owning customer only |
| `POST /api/bookings/{bookingId}/cancel` | `401` | Allow | `403` | Owning customer only |

---

## API Reference

All errors return a consistent JSON structure:
```json
{
  "timestamp": "2026-12-20T04:15:00Z",
  "status": 409,
  "code": "INSUFFICIENT_SEATS",
  "message": "Requested 2 seat(s), but only 1 seat(s) remain",
  "path": "/api/events/..."
}
```

### Quick End-to-End Flow (`curl`)

```bash
BASE="http://localhost:8080"

# 1. Register an Organizer
ORG_TOKEN=$(curl -s -X POST "$BASE/api/auth/register" \
  -H "Content-Type: application/json" \
  -d '{"name":"Alice Org","email":"organizer@example.com","password":"Password123!","role":"ORGANIZER"}' \
  | node -e "console.log(JSON.parse(require('fs').readFileSync(0,'utf8')).accessToken)")

# 2. Register a Customer
CUST_TOKEN=$(curl -s -X POST "$BASE/api/auth/register" \
  -H "Content-Type: application/json" \
  -d '{"name":"Bob Buyer","email":"customer@example.com","password":"Password123!","role":"CUSTOMER"}' \
  | node -e "console.log(JSON.parse(require('fs').readFileSync(0,'utf8')).accessToken)")

# 3. Organizer creates an event
EVENT_ID=$(curl -s -X POST "$BASE/api/events" \
  -H "Authorization: Bearer $ORG_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "title":"Spring Boot Conf 2027",
    "description":"Hands-on talks on distributed systems and Java.",
    "venue":"Main Auditorium",
    "startTime":"2027-03-10T09:00:00Z",
    "endTime":"2027-03-10T17:00:00Z",
    "priceCents":4900,
    "totalSeats":100
  }' | node -e "console.log(JSON.parse(require('fs').readFileSync(0,'utf8')).id)")

# 4. Browse events (public, supports q, venue, from, to, availableOnly, includeCancelled, page, size)
curl -s "$BASE/api/events?availableOnly=true&q=Spring"

# 5. Customer books 2 tickets -> triggers Background Task 1 (Booking Confirmation Email)
BOOKING_ID=$(curl -s -X POST "$BASE/api/events/$EVENT_ID/bookings" \
  -H "Authorization: Bearer $CUST_TOKEN" \
  -H "Idempotency-Key: order-001" \
  -H "Content-Type: application/json" \
  -d '{"seats":2}' | node -e "console.log(JSON.parse(require('fs').readFileSync(0,'utf8')).id)")

# 6. Check booking & email delivery audit log
curl -s "$BASE/api/bookings/$BOOKING_ID" -H "Authorization: Bearer $CUST_TOKEN"

# 7. Organizer updates event -> triggers Background Task 2 (Event Update Notification Email)
curl -s -X PATCH "$BASE/api/events/$EVENT_ID" \
  -H "Authorization: Bearer $ORG_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"venue":"Grand Ballroom B"}'

# 8. Organizer inspects background jobs & email delivery audit trail
curl -s "$BASE/api/events/$EVENT_ID/jobs" -H "Authorization: Bearer $ORG_TOKEN"
curl -s "$BASE/api/events/$EVENT_ID/email-logs" -H "Authorization: Bearer $ORG_TOKEN"
curl -s "$BASE/api/jobs/stats" -H "Authorization: Bearer $ORG_TOKEN"
```

---

## Background Tasks & Real Email Delivery

### Background Task 1: Booking Confirmation (`BOOKING_CONFIRMATION_EMAIL`)
- Enqueued **atomically** in the same transaction as the booking row (`JobEnqueueService.enqueueBookingConfirmation`).
- If `available_seats` is insufficient (`409 Conflict`), no job is created.
- Sends a multipart plain-text + HTML email containing: booking reference (`EVT-XXXXXXXX`), event title, venue, start/end time (UTC), seats booked, and total amount.

### Background Task 2: Event Update Notification (`EVENT_UPDATE_NOTIFICATION_EMAIL`)
- Triggered on `PUT /api/events/{id}`, `PATCH /api/events/{id}`, and `POST /api/events/{id}/cancel`.
- Computes an exact human-readable **diff summary** (e.g., `Venue changed from "Hall A" to "Hall B Mezzanine"`).
- Queries distinct customers with **`CONFIRMED`** bookings only (customers who cancelled are **excluded**).
- Fans out **one independent job per customer** inside the same DB transaction so a single failing address never blocks other notifications.
- No-op updates (where no field changed) do not spam customers.

### Job Lifecycle & Resilience
- **Atomic claiming:** `UPDATE background_jobs SET status = 'PROCESSING', locked_by = ?, locked_at = ?, attempts = attempts + 1 WHERE id = ? AND status = 'PENDING'`.
- **Stale-lock recovery:** Jobs stuck in `PROCESSING` longer than `JOB_STALE_LOCK_SECONDS` (default `120s`) are automatically returned to `PENDING`.
- **Exponential backoff:** Failed sends retry at `5s → 10s → 20s → 40s ...` (capped at `1800s`). After `max_attempts` (`5`), jobs transition to `DEAD_LETTER`.
- **Payload snapshots:** Email content is serialized into `payload_json` at enqueue time so subsequent mutations don't corrupt pending notifications.

### Configuring Real Email Providers

Set `EMAIL_PROVIDER` via environment variables:

1. **`resend`** (recommended for production inbox delivery):
   ```env
   EMAIL_PROVIDER=resend
   RESEND_API_KEY=re_xxxxxxxxxxxxx
   EMAIL_FROM=Event Booking <onboarding@resend.dev>
   ```
2. **`smtp`** (Gmail App Password, Brevo, Mailtrap, Mailgun, or local SMTP capture):
   ```env
   EMAIL_PROVIDER=smtp
   SMTP_HOST=smtp.gmail.com
   SMTP_PORT=587
   SMTP_USERNAME=you@gmail.com
   SMTP_PASSWORD=your-app-password
   SMTP_AUTH=true
   SMTP_STARTTLS=true
   EMAIL_FROM=Event Booking <you@gmail.com>
   ```
3. **`ethereal`** (default when unconfigured — zero API keys needed):
   - Auto-provisions a real **Ethereal Email** SMTP account via `https://api.nodemailer.com/user` at first send and sends real MIME emails over `smtp.ethereal.email:587`.
   - `GET /api/jobs/stats` returns `etherealInboxUrl` (`https://ethereal.email/messages`).

---

## Performance & Stress Test Results

Stress-tested using [scripts/stress-test.mjs](scripts/stress-test.mjs) (zero-dependency Node.js load generator with HTTP keep-alive) against the running Spring Boot JAR with real TCP SMTP delivery via [scripts/smtp-sink.py](scripts/smtp-sink.py).

**Test Environment:**
- Machine: Apple M2 (8 cores, 8 GB RAM)
- Runtime: Eclipse Temurin Java 17 (`-Xmx1g`), Spring Boot 3.5.7, `stress` profile
- Config: `TOMCAT_MAX_THREADS=250`, `TOMCAT_ACCEPT_COUNT=1000`, `DB_POOL_SIZE=50`, `JOB_WORKER_THREADS=8`, H2 in-memory (`MODE=PostgreSQL`)
- Note: 2,000 customer JWTs were pre-registered before the timed booking bursts so BCrypt registration cost did not distort booking latency.

### Results (2,000-User Benchmark Run)

| Scenario | Simultaneous Users | Wall Time | Throughput (Req/s) | `201 Created` | `409 Conflict` | Net/5xx Errors | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **FlashSale (100 seats)** | **2,000** | 723.5 ms | **2,764.4** | **100** | 1,771 | 129 (`ECONNRESET`) | 517.0 | 684.0 | 708.7 | 721.9 |
| Ramp (50 conc) | 50 | 40.1 ms | 1,245.4 | 50 | 0 | **0** | 25.9 | 38.7 | 39.8 | 39.8 |
| Ramp (100 conc) | 100 | 76.7 ms | 1,303.8 | 100 | 0 | **0** | 33.4 | 72.5 | 75.6 | 76.0 |
| Ramp (250 conc) | 250 | 144.9 ms | 1,725.5 | 250 | 0 | **0** | 95.5 | 139.4 | 143.1 | 143.5 |
| Ramp (500 conc) | 500 | 244.7 ms | 2,043.0 | 500 | 0 | **0** | 143.7 | 223.7 | 234.6 | 238.8 |
| **Ramp (1,000 conc)** | **1,000** | 404.5 ms | **2,472.4** | **1,000** | 0 | **0** | **230.9** | **359.2** | **384.3** | 393.6 |
| Ramp (1,500 conc) | 1,500 | 652.9 ms | 2,297.4 | 1,468 | 0 | 32 (`ECONNRESET`) | 350.6 | 531.8 | 557.3 | 587.5 |
| Ramp (2,000 conc) | 2,000 | 932.1 ms | 2,145.8 | 1,901 | 0 | 99 (`ECONNRESET`) | 587.6 | 841.9 | 875.2 | 895.2 |

### Key Findings

1. **Zero Overselling:** Under **2,000 simultaneous buyers** competing for **100 seats**, the post-test audit confirmed:
   - `availableSeats = 0` (expected `0`)
   - `confirmedBookings = 100` (expected `100`)
   - `oversold = NO (0)`
   - **Zero HTTP `5xx` errors** across all 9,320 booking requests.
2. **Simultaneous User Capacity (Single Instance):**
   - **~1,000 simultaneous booking requests** with **0% error rate**, **~2,472 req/s** throughput, and **359 ms p95 latency**.
   - Saturation begins between **1,000 and 1,500 simultaneous users**: throughput drops slightly (`2,472 → 2,297 req/s`) and OS TCP listen-backlog resets (`ECONNRESET`) appear (2.1% at 1,500, 5.0% at 2,000) — triggered by macOS `kern.ipc.somaxconn` burst queueing on the cold/high-concurrency spikes rather than JVM crashes.
3. **Async Queue Drain & Resilience Verified:**
   - **1,811 real TCP SMTP MIME emails** had already been sent and logged within **2.5 seconds** of the 2,000-user ramp finishing (`deadLetter = 0`), with the remaining `3,578` draining asynchronously without blocking booking requests.
   - In an earlier sandboxed run where SMTP sockets returned `EPERM`, the worker cleanly kept all 3,270 jobs in `PENDING` with exponential backoff retries (`5s → 10s → ...`) — confirming zero lost confirmation emails during email provider outages.
4. **Expected PostgreSQL Production Adjustment:**
   - On Render's free tier (shared CPU + network hop to managed PostgreSQL), single-row lock contention on a hot flash-sale event will be higher than in-memory H2; expect **~100–300 simultaneous users** comfortably on the free tier, scaling much higher with a dedicated PostgreSQL instance + horizontal API replicas + Redis/Kafka as noted below.

### Reproduce the Stress Test

```bash
# Terminal 1: real local TCP SMTP capture server
python3 scripts/smtp-sink.py --port 2525

# Terminal 2: run the API with the stress profile
PORT=8089 SPRING_PROFILES_ACTIVE=stress EMAIL_PROVIDER=smtp \
  SMTP_HOST=127.0.0.1 SMTP_PORT=2525 SMTP_AUTH=false SMTP_STARTTLS=false \
  java -Xmx1g -jar target/event-booking-api-1.0.0.jar

# Terminal 3: run the load generator
node scripts/stress-test.mjs --base-url http://127.0.0.1:8089 \
  --max-users 2000 --flash-seats 100 --ramp 50,100,250,500,1000,1500,2000
```

---

## Running Locally

```bash
# Set Java 17 (if multiple JDKs are installed)
export JAVA_HOME=$(/usr/libexec/java_home -v 17)

# Run with default file-backed H2 DB + auto-provisioned Ethereal real SMTP inbox
mvn spring-boot:run

# Or package and run JAR
mvn -DskipTests package
java -jar target/event-booking-api-1.0.0.jar
```

Copy [.env.example](.env.example) to see all configurable environment variables.

---

## Running Tests

```bash
mvn test
```

[EventBookingIntegrationTest.java](src/test/java/com/eventbooking/EventBookingIntegrationTest.java) runs against an embedded **real TCP RFC-5321 SMTP server** ([EmbeddedSmtpServer.java](src/test/java/com/eventbooking/support/EmbeddedSmtpServer.java)) and verifies:
1. Unauthenticated (`401`), cross-role (`403`), and cross-owner (`403`) RBAC enforcement across all endpoints.
2. Idempotency key replay (no duplicate booking / no double seat decrement) and booking cancellation seat restoration.
3. **Background Task 1:** Real MIME TCP SMTP booking confirmation email delivery + persisted `email_delivery_logs`.
4. **Background Task 2:** Real MIME TCP SMTP event update fan-out email with diff summary sent **only** to `CONFIRMED` customers (cancelled customers excluded).
5. **Concurrency Stress Check:** 60 concurrent threads racing for 20 seats → exactly 20 `201 Created`, 40 `409 Conflict`, 0 overselling, 20 queued jobs.

---

## Deploying to Render

This repo includes a multi-stage [Dockerfile](Dockerfile) and a [render.yaml](render.yaml) Blueprint that provisions:
- A Docker Web Service (`event-booking-api`) with `/api/health` checks and non-root JVM runtime (`-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0`).
- A managed PostgreSQL database (`event-booking-db`) wired automatically via `DB_HOST`, `DB_PORT`, `DB_NAME`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD`.
- Auto-generated `JWT_SECRET`.

### Steps
1. Push this repository to GitHub.
2. In the [Render Dashboard](https://dashboard.render.com/), click **New + → Blueprint** and select the repo.
3. Review the services (`event-booking-api` + `event-booking-db`) and click **Apply**.
4. For real customer inbox delivery, open `event-booking-api → Environment` and set:
   - **Resend:** `EMAIL_PROVIDER=resend`, `RESEND_API_KEY=...`, `EMAIL_FROM=...`
   - **Or SMTP:** `EMAIL_PROVIDER=smtp`, `SMTP_HOST=...`, `SMTP_PORT=587`, `SMTP_USERNAME=...`, `SMTP_PASSWORD=...`
   - **Or leave default (`ethereal`):** zero config real SMTP test inbox (check `GET /api/jobs/stats` for `etherealInboxUrl`).

*(Note: Free Render instances spin down after inactivity; cold starts take ~30–60s.)*

---

## Scaling & Production Roadmap

- **Multi-instance Worker Safety:** Switch `findDueJobIds` on PostgreSQL to `SELECT ... FOR UPDATE SKIP LOCKED` for zero-contention parallel polling across multiple worker nodes.
- **Hot-Event Sharding:** For ultra-hot concerts (10k+ concurrent users on one event), move seat reservation to Redis atomic Lua (`DECRBY` with check) or partition seat inventory into N counter buckets per event, reconciling asynchronously to PostgreSQL.
- **Rate Limiting & Bot Protection:** Add Bucket4j / API gateway rate limiting per IP and user on `/api/auth/**` and `/api/events/*/bookings`.
- **Database Migrations:** Introduce Flyway (`V1__init.sql`) once schema evolution begins.
- **Observability:** Add Spring Boot Actuator + Micrometer Prometheus metrics (booking latency histograms, queue depth, dead-letter count alerts).
- **Separate Worker Service:** Run `JOBS_ENABLED=false` on web replicas and deploy a dedicated worker process with `JOBS_ENABLED=true` so email spikes never compete with HTTP CPU/memory.
