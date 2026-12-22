# Phase 2 improvements

English | [Tiếng Việt](phase2-improvements.vi.md)

Phase 2 addresses the ten issues left open at the end of Phase 1 and adds several operational and query improvements beyond that list. This document explains how each change works, which design patterns it uses, and what trade-offs it accepts. Related architectural decisions live in [docs/adr/](adr/) (ADRs 0008 through 0011), and rerun k6 numbers live in [docs/loadtest-phase2/compare.md](loadtest-phase2/compare.md).

## Schema migrations and layer boundaries

Every new module keeps the layered architecture from [ADR 0001](adr/0001-framework-free-business-layer.md): the business layer imports only the standard JDK, and `ArchitectureTest` (ArchUnit) enforces that rule on every build. Six Flyway migrations cover the database changes for Phase 2:

| Migration | What it adds and why |
|---|---|
| `V10` | Creates the Admin audit log table with indexes for newest-first listing and filtering by the Admin who performed each action. |
| `V11` | Adds indexes for active bookings and booked-seat lookups (so occupancy checks can read directly from the index), an index for customer booking history pagination, and a version counter column on showtimes for optimistic locking. |
| `V12` | Creates the refresh token table storing only hashed tokens, grouped by login session family, with indexes for looking up sessions by account, family, or expiry time. |
| `V13` | Adds an email verification flag, a hashed verification token, and a token expiry timestamp to customer accounts. |
| `V14` | Creates the payment transaction ledger and refund outbox tables, enforcing unique idempotency keys, unique transaction references, at most one succeeded charge per booking, and an index on pending refunds due for retry. |
| `V15` | Adds a unique index on non-empty verification token hashes, an index on pending booking expiry times for background cleanup, and an index on active showtimes by movie and start time. |

## Resolving the 10 Phase 1 issues

### 1. Seat hoarding

In Phase 1, any newly registered account could hold Seats immediately, allowing a batch of free throwaway accounts to lock up a Showtime without paying. Phase 2 requires Customers to verify their email before creating a Hold and pairs that check with per-IP rate limiting on seat holds and verification resends.

When a Customer registers, the account starts as unverified. `EmailVerificationTokenGenerator` in the business layer creates a random 32-byte token encoded in URL-safe Base64 that expires after 15 minutes. Only its SHA-256 hash is stored in the database, protected by a unique index across non-null values so two accounts can never collide on the same token.

Token delivery goes through a `VerificationEmailSender` interface owned by the business layer. The current adapter writes a structured log entry with the raw token hidden by default; setting `LOG_VERIFICATION_TOKEN=true` exposes the full verification link for local development. In unit tests that do not care about email delivery, `AccountService` uses a built-in no-op implementation.

Two public endpoints handle the verification flow:

- `GET /api/auth/verify?token=...` hashes the submitted token, checks that it exists and has not expired, marks the account as verified, clears the stored token fields, and returns `204 No Content`. Missing, unknown, or expired tokens return `400`.
- `POST /api/auth/resend-verification` generates a fresh token for an unverified account. It always returns `204 No Content` for valid email addresses, whether the account exists or is already verified, so callers cannot test which emails are registered.

Before checking Seats or opening a write transaction, `BookingService` rejects unverified Customers with `409 Conflict` and increments a booking-conflict counter labeled as unverified email. The existing database rule of one live Pending Booking per Customer stays in place alongside per-IP rate limits of 20 seat holds per minute and 5 verification resends per minute.

Patterns used: Ports and Adapters (Dependency Inversion) to isolate token delivery behind an interface, and Null Object for the no-op sender used in tests.

### 2. Simulated payment

Phase 1 flipped a Pending Booking straight to Confirmed inside the database. Payments could not fail, retries had no idempotency protection, and cancelling a Showtime never asked a payment provider to return money. Phase 2 adds a pluggable gateway layer, an immutable payment ledger, and an asynchronous refund outbox ([ADR 0011](adr/0011-pluggable-payment-gateway-and-refund-outbox.md)).

The business layer defines `PaymentService` and interfaces for payment gateways, VNPay callback signature verification, and payment and refund storage. At startup, the configuration layer registers the available gateways and selects the default from the configured provider (`MOCK` or `VNPAY`):

- The mock gateway (`MOCK`, default) runs synchronously and returns `200 OK`, keeping the k6 booking load test working without external network calls. Callers can pass a test simulation token to mimic a declined card, insufficient funds, or a gateway outage; each records a failed transaction and returns `402 Payment Required` in RFC 9457 Problem Details format.
- The VNPay Sandbox gateway (`VNPAY`) builds a VNPay 2.1.0 checkout URL signed with HMAC-SHA512 and sets the checkout deadline to match the Hold expiry time. Starting a VNPay payment returns `202 Accepted` with the redirect URL. Final confirmation arrives asynchronously at `GET /api/payments/vnpay/ipn` (Instant Payment Notification), which checks the HMAC-SHA512 signature, verifies that VNPay's amount (sent in hundredths of a VND) matches the booking price multiplied by 100, skips already-processed orders, saves VNPay's transaction reference and payment timestamp for later refunds, and answers with VNPay's standard acknowledgement codes (success, order not found, already confirmed, invalid amount, or invalid signature). `GET /api/payments/vnpay/return` verifies the signature to display a result for the browser without confirming the Booking on its own.

Customers can view all payment attempts and refunds for their Booking at `GET /api/bookings/{id}/payments`.

`POST /api/bookings/{id}/payment` accepts an optional `Idempotency-Key` header (up to 128 characters, backed by a unique constraint in PostgreSQL). Replaying an explicit key returns the original outcome, while reusing the same key for another Booking or Customer returns `409 Conflict`. When a caller omits the header, the service still replays an existing succeeded payment or an existing pending payment for the same provider; if earlier attempts failed, it generates a fresh internal key automatically so the Customer can retry or switch providers without getting stuck on the old failure.

The payment transaction and refund tables keep the booking ID as a plain value without a foreign key to the `booking` table. Because expired and abandoned Holds are deleted ([ADR 0004](adr/0004-seat-contention-via-unique-constraint-and-lazy-holds.md)), omitting the foreign key keeps the financial ledger intact after a Hold disappears. A partial unique index permits at most one succeeded charge per Booking. If a charge or late IPN succeeds after the Hold expired, after the Showtime was cancelled, or after another payment already won, the service records a compensating refund entry so the Customer gets their money back.

When an Admin cancels a Showtime, the repository adapter deletes Pending Bookings, marks Confirmed Bookings as Refunded, and queues one refund record per paid booking inside the same database transaction ([ADR 0005](adr/0005-showtime-cancellation-in-one-adapter-transaction.md)), ignoring duplicates via the refund idempotency key. A background worker polls every 5 seconds, claims up to 20 due refunds using `SELECT ... FOR UPDATE SKIP LOCKED` with a 60-second lease so parallel instances never grab the same row, and calls the payment gateway outside any database transaction to avoid holding connections during slow network requests. Failed refunds retry with exponential backoff starting at 30 seconds, capped at 1 hour, for up to 5 attempts. Entries that exhaust retries are marked failed, increment the failed-refund metric, and trigger a critical Prometheus alert.

Patterns used: Strategy and Ports and Adapters for swappable gateways, Transactional Outbox for atomic refund queuing, Idempotent Receiver for safe retries, and Compensating Transaction for late or duplicate payments.

### 3. Tokens cannot be revoked

Phase 1 issued a single HS256 JWT valid for an hour with no logout or revocation path. Phase 2 splits authentication into short-lived stateless access tokens and revocable refresh tokens ([ADR 0009](adr/0009-short-lived-access-token-and-revocable-refresh-token.md)).

- Access tokens remain stateless HS256 JWTs, shortened from 1 hour to 15 minutes (configurable via environment variable), so read and booking requests do not query the database to check token validity.
- Refresh tokens are 256-bit random opaque strings encoded in URL-safe Base64 and last 7 days by default. The database stores only the 64-character SHA-256 hash alongside a login family identifier and a revocation timestamp.

Each login starts a new token family. When a client calls `POST /api/auth/refresh`, the service checks that the token exists, has not expired, and has not been revoked, then marks that old token as revoked with a single atomic conditional update (succeeding only if it was still active) and issues a new token inside the same family. If someone presents an already-revoked token, or loses a race against a concurrent refresh carrying the same token, the service revokes the entire family and returns `401`. That limits the damage if a refresh token is stolen and used in parallel with the legitimate user.

`POST /api/auth/logout` revokes a single refresh token idempotently and returns `204 No Content`. `POST /api/auth/logout-all` requires a valid access token and revokes every active session belonging to that account. Changing a password via `POST /api/me/password` revokes all active refresh tokens as well.

Trade-off: an access token issued before logout stays valid for up to 15 minutes until it expires naturally. That window avoids adding a database or Redis denylist lookup to every authenticated API call.

Patterns used: Refresh Token Rotation with family-based reuse detection, Repository (Ports and Adapters) for token persistence, and atomic conditional updates to block concurrent reuse.

### 4. No rate limiting

Without request throttling, login was open to password guessing and any endpoint could be flooded. Phase 2 adds a token-bucket rate limiter built with Bucket4j and Caffeine.

Each client bucket tracks a fixed number of allowed requests per minute and refills automatically every minute. Keeping those buckets inside a Caffeine cache capped at 100,000 entries, expiring entries idle for an hour, prevents memory from growing without bound under traffic from many different IP addresses.

The rate-limit filter runs inside Spring Security's filter chain immediately after JWT authentication instead of being registered as a separate servlet filter, so it executes once per request and already knows the signed-in account ID. It strips any deployment path prefix from the request URI so route matching behaves identically in tests and non-root deployments. Enabling native forwarded-header handling in Spring Boot lets the filter inspect the real client IP forwarded by Nginx rather than the proxy container's address.

Public documentation pages and health checks are exempt. All `/api/**` routes are governed by five tiers:

| Protected scope | Limit |
|---|---|
| Login (`POST /api/auth/login`) | 10 requests per minute per IP |
| Resending email verification (`POST /api/auth/resend-verification`) | 5 requests per minute per IP |
| All other `/api/**` endpoints | 120 requests per minute per IP |
| Creating a seat Hold (`POST /api/bookings`), applied in addition to the general IP limit | 20 requests per minute per IP |
| Any authenticated request, applied per signed-in account in addition to the IP limit | 90 requests per minute per account |

Requests exceeding a limit receive `429 Too Many Requests` in Problem Details format with a `Retry-After: 60` header asking clients to wait a minute.

Trade-off: buckets are stored in memory inside each application instance. In a two-instance deployment behind Nginx, each instance enforces these caps separately until backed by a shared store such as Redis.

Patterns used: Chain of Responsibility (a servlet filter inside the security chain) and Token Bucket.

### 5. Single Admin

Phase 1 created one Admin from environment variables, reset its password on every restart, and left no record of Admin changes. Phase 2 adds multi-admin management, runtime password rotation, and an audit trail.

- Startup seeding now creates the bootstrap Admin only when no Admin account exists in the database yet. Password changes and additional Admins created at runtime survive restarts, and catching duplicate-email errors keeps parallel container startups safe.
- `AdminAccountController` exposes `GET /api/admin/admins` (paginated) and `POST /api/admin/admins` (creating pre-verified Admin accounts), both limited to callers with the Admin role.
- `POST /api/me/password` lets any signed-in user update their password at runtime after confirming their current password. It revokes all active refresh tokens and writes an audit entry whenever the caller is an Admin.
- The audit log table records who acted, what kind of action they ran (creating, updating, or deleting movies and cinemas; creating or deleting auditoriums; creating, cancelling, or deleting showtimes; creating an Admin; or changing an Admin password), which resource type and ID were affected, a human-readable summary, and the timestamp. Admins browse these entries newest-first via paginated `GET /api/admin/audit-logs`.

Patterns used: Audit Log (Activity Trail) and Repository (Ports and Adapters) for audit storage.

### 6. Seat contention settled by the database alone

In the Phase 1 baseline ([loadtest-baseline.md](loadtest-baseline.md)), the `contention` and `race` scenarios held at 200-400 it/s and spent 51-149 s of database time per step reading which Seats were taken. Losing inserts also triggered transaction rollbacks and full-showtime scans to build `409` responses. Phase 2 keeps `UNIQUE(showtime_id, seat_id)` as the final safeguard while cutting query cost and adding four pluggable strategies ([ADR 0008](adr/0008-seat-contention-optimizations-and-pluggable-strategies.md)).

Database migration `V11` adds three things: a partial index covering only active (Pending or Confirmed) bookings per Showtime, a covering index on booked seats that includes the seat ID so occupancy checks avoid touching the main table, and a numeric version column on showtimes for optimistic locking.

In the booking repository, a targeted occupancy query checks only the Seats the Customer actually requested, instead of reading every occupied Seat in the Showtime. That query powers both a pre-transaction fast-path check (rejecting already-taken Seats before acquiring locks or starting a write transaction) and the list of taken Seats returned in `409` errors, preserving the caller's original order. Expired-hold cleanup was also split from one combined `OR` query into two separate deletes (one for the Customer's own lapsed Hold, one for lapsed Holds on the requested Seats) so PostgreSQL can use a dedicated index for each.

An environment setting selects one of four concurrency strategies inside `JpaBookingRepository`:

| Strategy | How it coordinates concurrent writes | Multi-instance safe |
|---|---|---|
| Pessimistic advisory locks (`PESSIMISTIC_LOCK`, default) | Runs the fast-path check, then takes transaction-scoped PostgreSQL advisory locks on each requested `(showtime, seat)` pair in sorted seat-ID order and re-checks occupancy under the lock before inserting. This eliminates unique-constraint rollbacks and seat-order deadlocks. | Yes |
| Database unique constraint (`UNIQUE_CONSTRAINT`) | Runs the fast-path check, then inserts directly and lets PostgreSQL's unique index decide the winner, retrying once if two lapsed-hold deletes deadlock. | Yes |
| Optimistic locking (`OPTIMISTIC_LOCK`) | Runs the fast-path check, then increments the Showtime's version counter only if it still matches the version just read. When concurrent writers touch different Seats, it retries up to 3 times by default; if the target Seats were taken, it fails immediately with `409`. Hot Showtimes contend on that single Showtime row. | Yes |
| In-memory booking queue (`BOOKING_QUEUE`) | Runs the fast-path check, then routes the write into one of 64 single-thread daemon worker pools chosen by hashing the showtime ID (each queue holds up to 256 tasks with a 2-second timeout), serializing writes for the same Showtime inside the JVM. | Single JVM only (multiple instances still fall back to the database unique constraint) |

To compare strategies, the repository records Prometheus metrics tagged by strategy name: how many requests were rejected early by the fast path, total booking attempts by outcome, how many retries happened (deadlocks or version conflicts), and how long booking persistence took. In the Kaggle Phase 2 runs, `contention` rose from 200 / 400 it/s to 800 / 600 it/s and `race` rose from 200 / 300 it/s to 600 / 600 it/s.

Patterns used: Strategy for swappable concurrency algorithms, Fast-Path Guard, Deterministic Lock Ordering, Optimistic Concurrency Control, and Striped Executor Queue.

### 7. Seat layouts re-read every request

An Auditorium's seat layout never changes after creation, yet fetching seats by auditorium was the slowest SQL query in the Phase 1 `browse` scenario.

`JpaAuditoriumRepository` now caches the immutable business-layer `Auditorium` object in a bounded Caffeine cache holding up to 100 rooms and evicting entries idle for 2 hours. Creating or updating an auditorium refreshes its cache entry, and deleting it invalidates the entry so stale layouts are never served.

The read method intentionally avoids declarative `@Transactional`. Instead, it executes a programmatic read-only transaction only inside the cache-miss loader. When a layout is already cached, the call returns straight from memory without borrowing a HikariCP connection or sending `BEGIN READ ONLY` to PostgreSQL. In the Phase 2 load tests, the seat layout query dropped out of the top SQL list for both `browse` and `book`.

Patterns used: Cache-Aside and lazy programmatic transaction management (opening a DB transaction only on a cache miss).

### 8. Single instance

Phase 1 ran one application container bound directly to port 8080 on the host, leaving a single point of failure with no graceful shutdown. Phase 2 deploys two stateless instances behind Nginx ([ADR 0010](adr/0010-multi-instance-and-load-balancer.md)).

In `docker-compose.yml`, `app-1` and `app-2` share a common configuration template, stay on the internal Docker network with no published host ports, and report readiness through a container health check calling `/actuator/health`. Nginx is the only entry point bound to the host port (`8080` by default) and exposes its own `/nginx-health` endpoint.

Nginx routes traffic to whichever healthy backend currently has the fewest active connections (`least_conn`). After two consecutive failures, it marks an instance unavailable for 10 seconds and retries eligible errors on the other instance. Persistent HTTP/1.1 connections (up to 32 idle sockets) reduce TCP setup cost, forwarding headers pass the original client IP and protocol through to Spring Boot, and a custom upstream-address response header makes load-balancing and failover checks easy to inspect. Spring Boot is configured for graceful shutdown with a 20-second drain window so active bookings and payments finish before a stopping container exits.

Every shared mechanism works cleanly across multiple instances: JWTs share the same signing secret, refresh tokens live in PostgreSQL, seat contention defaults to PostgreSQL advisory locks, Flyway locks migrations in the database, Admin seeding tolerates parallel inserts, the refund worker skips rows claimed by another instance, scheduled cleanup uses a database advisory lock, and Prometheus scrapes both instances independently.

Trade-off: Docker Compose still runs one Nginx container and one PostgreSQL primary. High-availability production deployments would put a managed cloud load balancer and replicated database around the same stateless application tier.

Patterns used: Reverse Proxy / Load Balancer with passive failover, Shared-Nothing Stateless Tier, and Graceful Shutdown.

### 9. Thin observability

Phase 1 exposed only basic health checks and default metrics. Phase 2 adds structured logging, request correlation, domain metrics, distributed tracing, a dashboard, and alerts.

- Structured logs: console output defaults to ECS JSON so log shippers can index fields without regex parsing.
- Request correlation: a high-priority servlet filter reads an incoming `X-Request-Id` header (or generates a UUID if the header is missing, overly long, or contains control characters), stores it in the logging context (MDC), and echoes it back in the response. An MVC interceptor adds the signed-in user's account ID to the logging context for the duration of the controller call and clears it afterward. When tracing is enabled, OpenTelemetry automatically attaches trace and span IDs to the same log lines.
- Prometheus metrics (scraped from `/actuator/prometheus`, with HTTP latency percentile histograms enabled):
  - Booking lifecycle counters track newly created holds, total seats held, paid bookings, abandoned holds, and rejected conflicts grouped by reason (for example, unverified email, taken seats, or expired hold).
  - Contention metrics track deadlock retries, early fast-path rejections, booking attempts by strategy and outcome, retry counts, and persistence timing.
  - Payment and refund counters track initiated, succeeded, and failed payments by provider and failure reason, plus enqueued, succeeded, and failed refunds.
- Tracing and local stack: running Docker Compose with the `observability` profile and tracing enabled launches Prometheus (port 9090), Grafana Tempo (port 3200, collecting OpenTelemetry traces over OTLP), and Grafana (port 3000) with pre-provisioned datasources and an overview dashboard.
- Alerting: seven Prometheus alert rules watch for an unreachable API instance, HTTP 5xx rates above 1%, booking creation p95 latency above 500 ms, threads waiting for database connections for over 2 minutes, booking conflict spikes above 5 per second, payment failure rates above 10%, and any permanently failed refund requiring manual follow-up.

Patterns used: Ports and Adapters and Null Object for decoupled business metrics, plus servlet filters and MVC interceptors for cross-cutting request context.

### 10. No pagination

In Phase 1, listing movies, cinemas, or bookings returned every row in a single array. Phase 2 applies consistent pagination using page numbers starting at 1 across five list endpoints.

The business layer defines a JDK-only `PageResult` record carrying the current page's items, the 1-based page number, page size, total item count, and total page count. It clamps invalid page numbers up to 1, defaults the page size to 20, caps it at 100, and lets services convert domain items without depending on Spring Data's `Page`. The API layer mirrors that structure in `PageResponse`.

Persistence adapters convert 1-based page numbers into Spring Data's 0-based paging requests and add a deterministic tie-breaker sort (for example, newest creation time first and ascending ID for bookings and audit logs) so items never jump between pages when timestamps match. Pagination covers:

- `GET /api/movies`
- `GET /api/cinemas`
- `GET /api/bookings`
- `GET /api/admin/audit-logs`
- `GET /api/admin/admins`

Patterns used: Value Object / Pagination Wrapper to keep paging contracts clean across layers.

## Additional improvements

Several changes landed outside the ten-item Phase 1 table.

### Multi-instance-safe scheduled housekeeping

Expired refresh tokens and untouched abandoned Holds previously lingered in PostgreSQL until touched lazily or cleared manually. A scheduled cleanup job (`HousekeepingRunner`) now runs every 5 minutes by default.

Each run opens a database transaction and tries to acquire a non-blocking PostgreSQL advisory lock. If another instance already holds that lock for the current cycle, the second instance returns immediately without doing duplicate work. The winning instance deletes refresh tokens past their 1-day retention window and Pending Bookings past a 5-minute grace period after expiry, assisted by the `V15` partial index on pending expiry timestamps.

Pattern used: Distributed Lock via PostgreSQL advisory lock.

### N+1 query fixes and extra indexes

Listing a Cinema's auditoriums previously triggered N+1 queries by loading every room's seat layout. `AuditoriumEntityRepository` now projects directly into a lightweight `AuditoriumSummary` record containing only room metadata in a single query for `GET /api/cinemas/{id}/auditoriums`.

For paginated customer booking lists, Hibernate batch fetching (`@BatchSize` of 50) loads booked seats in groups instead of firing one query per booking. Migration `V15` also adds a partial index on active showtimes filtered by movie and start time, along with the unique index on non-null verification token hashes.

Patterns used: Read Model / Projection DTO and Batch Fetching.

### Nginx edge hardening and deployment config

Nginx returns `403` to external requests under `/actuator/` while leaving `/actuator/health` accessible; Prometheus continues scraping metrics from both application instances internally over the Docker network. The proxy hides its server version, caps request bodies at 1 MB, compresses JSON and text responses larger than 1 KB with gzip, and sends browser security headers that block MIME-type sniffing, iframe embedding, and referrer leakage.

Native forwarded-header handling lets Spring Security and the rate limiter see real client IPs and protocols behind Nginx. `docker-compose.yml` also turns the host-exposed application and database ports into configurable environment variables.

### Phase 2 load test comparison

Rerunning the Kaggle k6 suite produced the following highest held rates against the Phase 1 baseline (full notes and charts in [docs/loadtest-phase2/compare.md](loadtest-phase2/compare.md)):

| Scenario | Baseline (Run 1 / Run 2) | Phase 2 (Run 1 / Run 2) | Notes |
|---|---:|---:|---|
| `account` | 1,200 / 1,200 it/s | 800 / 1,200 it/s | Run 1 missed the 200 ms p95 cutoff at 1,200 it/s (221.9 ms); Run 2 held at 126.9 ms |
| `browse` | 400 / 400 it/s | 400 / 400 it/s | k6 CPU reached 93-94% at 600 it/s; seat layout SQL left top queries |
| `book` | 50 / none | 75 / 75 it/s | Higher despite adding payment ledger writes |
| `contention` | 200 / 400 it/s | 800 / 600 it/s | 1.5x-4x higher with the new booking/seat indexes and auditorium cache |
| `race` | 200 / 300 it/s | 600 / 600 it/s | 2x-3x higher |

## Design patterns used in Phase 2

| Pattern | Where it is used | Problem it solves |
|---|---|---|
| Ports and Adapters (Dependency Inversion) | Email verification delivery, payment gateways, token and audit storage, metrics reporting | Keeps the business layer free of Spring, JPA, and HTTP client imports |
| Strategy | Seat contention coordinator and payment gateway selection | Lets operators switch concurrency or payment providers through configuration |
| Transactional Outbox | Showtime cancellation queuing refund rows for a background worker | Guarantees paid cancellations queue refunds atomically without calling external APIs inside a DB transaction |
| Idempotent Receiver | Payment idempotency keys, refund unique keys, and single-session logout | Keeps network retries safe across clients and multiple app instances |
| Compensating Transaction | Automatic refunds when a payment or late IPN arrives after a Hold expires or Showtime cancels | Prevents charging Customers without a confirmed ticket |
| Cache-Aside with lazy transaction | Auditorium layout caching | Eliminates repeated seat queries and avoids borrowing DB connections on cache hits |
| Token Bucket | Bucket4j and Caffeine rate limiter | Smooths burst traffic and enforces per-minute quotas with bounded memory |
| Chain of Responsibility | Rate-limit filter, request-ID filter, and user-ID logging interceptor | Enforces throttling and request tracing outside controllers |
| Distributed Lock (Advisory Lock) | Scheduled housekeeping and pessimistic seat locking | Coordinates cleanup jobs and concurrent seat writes across instances via PostgreSQL |
| Optimistic Concurrency Control | Showtime version counter strategy | Detects overlapping updates without holding advisory locks |
| Striped Executor Queue | Per-showtime worker pools | Serializes concurrent booking writes for the same Showtime within one JVM |
| Null Object | Default no-op email sender and metrics adapters | Keeps unit tests clean without null checks in business code |
| Audit Log | Admin action tracking and query API | Preserves accountability for catalogue changes and Admin security updates |
| Read Projection and Batch Fetching | Auditorium summaries and batched booked-seat reads | Removes N+1 queries on list endpoints |
| Value Object / Pagination Wrapper | Framework-free page result and API page response | Standardizes paginated APIs without exposing Spring Data types in the business layer |
