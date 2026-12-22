# ADR 0010: Multi-instance deployment and load balancer

English | [Tiếng Việt](0010-multi-instance-and-load-balancer.vi.md)

- Status: Proposed / Finalized for Implementation
- Date: 2026-12-12
- Related: Issue #8 (Single instance), [ADR 0008](0008-seat-contention-optimizations-and-pluggable-strategies.md), [ADR 0009](0009-short-lived-access-token-and-revocable-refresh-token.md)

## Context

The previous `docker-compose.yml` ran a single `app` container bound directly to `127.0.0.1:8080`:

- Single point of failure (SPOF): if that container crashes, runs out of memory, or restarts during a release, the entire service goes down.
- No horizontal scaling: all traffic lands on one JVM with no load balancer in front.
- No graceful shutdown or health check: stopping the container abruptly can interrupt in-flight requests such as payments or bookings.

## Statelessness review

Before running multiple instances, we checked every component that holds state:

| Component | Multi-instance status | Notes |
|---|---|---|
| Authentication (JWT and refresh token) | Safe | Access tokens are stateless HS256 JWTs signed with the shared `JWT_SECRET`; refresh tokens are stored centrally in PostgreSQL. |
| Booking and seat contention | Safe with database strategies | Use `PESSIMISTIC_LOCK` (default), `UNIQUE_CONSTRAINT`, or `OPTIMISTIC_LOCK`. Do not use `BOOKING_QUEUE`, because its worker queues live in memory inside each JVM. |
| Database migration (Flyway) | Safe | Flyway takes a PostgreSQL lock so instances starting together never collide on migrations. |
| Admin bootstrap (`ensureAdmin`) | Safe | Catches duplicate-email errors if several instances try to create the initial Admin at the same moment during startup. |
| Seat layout cache | Acceptable | Auditorium layouts never change after creation, so each instance keeping a local copy lowers database load safely. |
| Observability (Prometheus) | Needs update | `prometheus.yml` previously pointed at a single `app:8080` target and must scrape both `app-1:8080` and `app-2:8080`. |

## Architectural decision

Run two stateless instances (`app-1` and `app-2`) behind an Nginx reverse proxy and load balancer in Docker Compose:

```mermaid
flowchart LR
    client([HTTP Client / k6]) --> nginx["<b>Nginx Load Balancer</b><br/>127.0.0.1:8080<br/>least_conn + passive failover"]
    nginx --> app1["<b>app-1</b><br/>Spring Boot :8080<br/>graceful shutdown"]
    nginx --> app2["<b>app-2</b><br/>Spring Boot :8080<br/>graceful shutdown"]
    app1 --> db[(PostgreSQL 17)]
    app2 --> db
    prom[Prometheus] -. scrape .-> app1
    prom -. scrape .-> app2
```

### Nginx configuration (`deploy/nginx/nginx.conf`)

Nginx routes requests using the least-connections algorithm (`least_conn`), sending each new call to whichever healthy instance currently has the fewest active connections. That fits an API where quick browse reads mix with slower booking writes.

For passive failover, each backend allows two failed attempts (`max_fails=2`) before Nginx marks it unavailable for 10 seconds (`fail_timeout=10s`). When a request encounters a connection error, timeout, or upstream gateway error (502, 503, or 504), `proxy_next_upstream` retries it against the other healthy instance. That retry is safe for connection failures and idempotent operations.

Nginx forwards the original host, client IP (`X-Real-IP` and `X-Forwarded-For`), and protocol (`X-Forwarded-Proto`), while leaving `X-Request-Id` intact. It adds an `X-Upstream-Addr` response header showing which backend IP served the request so load balancing and failover can be verified easily. It also keeps up to 32 idle HTTP/1.1 connections open to the upstreams (`keepalive 32`) to avoid repeated TCP handshakes.

### Application configuration (`application.yml` and `Dockerfile`)

Spring Boot enables graceful shutdown with a 20-second drain window so active bookings or payments finish before the process stops:

```yaml
server:
  shutdown: graceful
spring:
  lifecycle:
    timeout-per-shutdown-phase: 20s
```

Each container runs a periodic health check using `wget` (built into Alpine Linux) against `http://127.0.0.1:8080/actuator/health` every 10 seconds. The default seat contention strategy stays `PESSIMISTIC_LOCK` across every instance.

### Docker Compose (`docker-compose.yml`)

A shared YAML anchor (`x-app-common`) supplies the common build, image, environment variables, and health check settings for both `app-1` and `app-2`. Neither instance publishes port 8080 to the host; both stay inside the internal Docker network. Nginx (`nginx:1.27-alpine`) is the only container exposed on `127.0.0.1:8080:80`, and it waits until both application instances report healthy (`service_healthy`) before starting.

### Observability update (`observability/prometheus/prometheus.yml`)

The `cinema-api` scrape job lists both `app-1:8080` and `app-2:8080` so Prometheus collects metrics separately from each instance.

## Verification

1. Load balancing: run `docker compose up --build -d`, send repeated requests to `GET http://127.0.0.1:8080/actuator/health`, and check that `X-Upstream-Addr` alternates between the IPs of `app-1` and `app-2`.
2. Failover: stop `app-1` with `docker compose stop app-1`, keep calling `GET /api/movies` and `GET /actuator/health`, and confirm `200 OK` responses continue from `app-2`. Restart `app-1` with `docker compose start app-1`; after the 10-second cooldown, Nginx puts it back into rotation automatically.
3. Cross-instance behavior: log in on `app-1`, then use the issued access and refresh tokens to call APIs and create a booking on `app-2`, confirming session state stays consistent across instances.

## Trade-offs

- Local dev and demo setups still run one Nginx container. Production deployments rely on a managed cloud load balancer (such as ALB, NLB, or Cloudflare) for proxy-tier redundancy.
- PostgreSQL remains a single primary node. Database read replicas and high availability fall outside the scope of this ADR.
- `BOOKING_QUEUE` cannot be used when scaling horizontally. Sharing a booking queue across multiple instances would require an external message broker (such as Redis, RabbitMQ, or Kafka) instead of in-memory queues.
