# ADR 0010: Chốt giải pháp Multi-Instance & Load Balancer (Failover và Horizontal Scaling)

- **Trạng thái:** Proposed / Finalized for Implementation
- **Ngày:** 2026-12-12
- **Liên quan:** Vấn đề #8 (Chỉ một instance), [ADR 0008](0008-seat-contention-optimizations-and-pluggable-strategies.md), [ADR 0009](0009-short-lived-access-token-and-revocable-refresh-token.vi.md)

---

## 1. Bối cảnh & Vấn đề

Hiện tại, cấu hình triển khai trong `docker-compose.yml` chỉ khởi chạy **một container `app` duy nhất** bind trực tiếp ra `127.0.0.1:8080`:

- **Single Point of Failure (SPOF):** Khi container `app` gặp sự cố, OOM, hoặc khởi động lại khi cập nhật phiên bản, toàn bộ dịch vụ bị gián đoạn.
- **Không thể mở rộng ngang (Horizontal Scaling):** Toàn bộ lưu lượng đổ vào một JVM duy nhất; chưa có tầng điều phối tải (Load Balancer).
- **Thiếu cơ chế dừng mềm (Graceful Shutdown) & Healthcheck:** Dừng container đột ngột có thể cắt ngang các request đang xử lý (ví dụ: thanh toán hoặc đặt vé).

---

## 2. Đánh giá tính Stateless của ứng dụng hiện tại

Trước khi nhân bản nhiều instance, các thành phần trạng thái của ứng dụng đã được rà soát:

| Thành phần | Trạng thái khi chạy Multi-Instance | Ghi chú |
|---|---|---|
| **Xác thực (JWT + Refresh Token)** | An toàn | Access Token stateless (HS256 dùng chung `JWT_SECRET`); Refresh Token lưu tập trung trên PostgreSQL. |
| **Đặt vé & Tranh chấp ghế** | An toàn với DB strategy | Phải dùng `PESSIMISTIC_LOCK` (mặc định), `UNIQUE_CONSTRAINT` hoặc `OPTIMISTIC_LOCK`. **Không dùng** `BOOKING_QUEUE` vì hàng đợi nằm in-memory theo từng JVM. |
| **Database Migration (Flyway)** | An toàn | Flyway dùng PostgreSQL lock nên nhiều instance khởi động song song không xung đột migration. |
| **Admin Bootstrap (`ensureAdmin`)** | An toàn | Đã bắt `EmailTakenException` khi nhiều instance cùng khởi tạo tài khoản Admin lúc startup. |
| **Seat Layout Cache** | Chấp nhận được | Layout phòng chiếu bất biến sau khi tạo; cache cục bộ giúp giảm tải DB trên từng instance. |
| **Observability (Prometheus)** | Cần cập nhật | `prometheus.yml` đang hardcode `app:8080`, cần scrape tất cả các instance (`app-1:8080`, `app-2:8080`). |

---

## 3. Quyết định kiến trúc

Áp dụng mô hình **nhiều instance stateless (`app-1`, `app-2`) đứng sau Reverse Proxy / Load Balancer (Nginx)** trên Docker Compose:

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

### 3.1. Cấu hình Nginx (`deploy/nginx/nginx.conf`)
- **Thuật toán cân bằng tải:** `least_conn` (phù hợp với API có độ trễ khác nhau giữa browse và book).
- **Failover tự động (Passive Healthcheck):**
  - `server app-1:8080 max_fails=2 fail_timeout=10s;`
  - `server app-2:8080 max_fails=2 fail_timeout=10s;`
  - `proxy_next_upstream error timeout http_502 http_503 http_504;` để tự động chuyển sang instance khỏe mạnh khi một instance không phản hồi (chỉ áp dụng an toàn cho kết nối lỗi/idempotent).
- **Forwarding & Observability:**
  - Chuyển tiếp `Host`, `X-Real-IP`, `X-Forwarded-For`, `X-Forwarded-Proto`, và giữ nguyên `X-Request-Id`.
  - Gắn thêm response header `X-Upstream-Addr` (`$upstream_addr`) để dễ dàng kiểm chứng cân bằng tải và failover.
  - Bật HTTP/1.1 keepalive tới upstream (`keepalive 32;`) để giảm chi phí tạo kết nối TCP.

### 3.2. Cấu hình ứng dụng (`application.yml` & `Dockerfile`)
- **Graceful Shutdown** trong `src/main/resources/application.yml`:
  ```yaml
  server:
    shutdown: graceful
  spring:
    lifecycle:
      timeout-per-shutdown-phase: 20s
  ```
- **Container Healthcheck:** Dùng `wget` (có sẵn trong `alpine`) kiểm tra `http://127.0.0.1:8080/actuator/health` định kỳ mỗi 10s.
- **Chiến lược tranh chấp ghế:** Giữ mặc định `BOOKING_CONTENTION_STRATEGY=PESSIMISTIC_LOCK` cho tất cả các instance.

### 3.3. Cấu hình Docker Compose (`docker-compose.yml`)
- Dùng YAML anchor `x-app-common` chia sẻ build/image/environment/healthcheck giữa `app-1` và `app-2`.
- `app-1` và `app-2` **không publish cổng 8080 ra host**, chỉ giao tiếp qua mạng nội bộ Docker.
- Service `nginx` (`nginx:1.27-alpine`) publish duy nhất `127.0.0.1:8080:80`, `depends_on` `app-1` và `app-2` ở trạng thái `service_healthy`.

### 3.4. Cập nhật Observability (`observability/prometheus/prometheus.yml`)
- Cập nhật target scrape của job `cinema-api` thành `["app-1:8080", "app-2:8080"]` để theo dõi metrics độc lập trên từng instance.

---

## 4. Kế hoạch kiểm chứng

1. **Cân bằng tải (Load Balancing):**
   - Khởi chạy `docker compose up --build -d`.
   - Gửi nhiều request liên tiếp tới `GET http://127.0.0.1:8080/actuator/health` và kiểm tra header `X-Upstream-Addr` phân bổ đều giữa IP của `app-1` và `app-2`.
2. **Chịu lỗi (Failover):**
   - Dừng `app-1` (`docker compose stop app-1`).
   - Tiếp tục gửi request tới `http://127.0.0.1:8080/api/movies` và `GET /actuator/health` → xác nhận hệ thống vẫn trả về `200 OK` qua `app-2`.
   - Khởi động lại `app-1` (`docker compose start app-1`) → sau `fail_timeout=10s`, Nginx tự đưa `app-1` trở lại pool.
3. **Tính đúng đắn nghiệp vụ xuyên instance:**
   - Đăng nhập trên `app-1` → dùng Access Token/Refresh Token gọi API và đặt vé trên `app-2` → xác nhận hoạt động đồng nhất.

---

## 5. Rủi ro & Đánh đổi

- **Nginx đơn lẻ ở môi trường Compose:** Trong môi trường dev/demo cục bộ, chỉ có 1 container Nginx; ở production thực tế, tầng Load Balancer sẽ do Cloud LB (ALB/NLB/Cloudflare) đảm nhiệm với HA sẵn có.
- **PostgreSQL vẫn là single primary:** Việc mở rộng tầng DB (read replica / HA) nằm ngoài phạm vi ADR này.
- **Không dùng `BOOKING_QUEUE` khi scale ngang:** Nếu cần hàng đợi đặt vé phân tán ở nhiều instance trong tương lai, phải chuyển sang message broker (Redis/RabbitMQ/Kafka) thay vì hàng đợi in-memory.
