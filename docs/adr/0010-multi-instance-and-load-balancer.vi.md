# ADR 0010: Multi-Instance và Load Balancer (Failover và Horizontal Scaling)

[English](0010-multi-instance-and-load-balancer.md) | Tiếng Việt

- Trạng thái: Proposed / Finalized for Implementation
- Ngày: 2026-12-12
- Liên quan: Vấn đề #8 (Chỉ một instance), [ADR 0008](0008-seat-contention-optimizations-and-pluggable-strategies.vi.md), [ADR 0009](0009-short-lived-access-token-and-revocable-refresh-token.vi.md)

## Bối cảnh

Cấu hình `docker-compose.yml` trước đó chỉ chạy một container `app` gắn trực tiếp ra `127.0.0.1:8080`:

- Điểm lỗi đơn (SPOF): nếu container đó gặp sự cố, tràn bộ nhớ hoặc khởi động lại khi cập nhật phiên bản, toàn bộ dịch vụ bị gián đoạn.
- Không mở rộng ngang được: mọi lưu lượng đổ vào một JVM duy nhất và chưa có tầng điều phối tải ở phía trước.
- Chưa có cơ chế dừng mềm (graceful shutdown) hay kiểm tra sức khỏe: tắt container đột ngột có thể cắt ngang các request đang chạy như đặt vé hoặc thanh toán.

## Đánh giá tính stateless

Trước khi chạy nhiều instance, chúng tôi rà soát lại mọi thành phần có giữ trạng thái:

| Thành phần | Trạng thái khi chạy nhiều instance | Ghi chú |
|---|---|---|
| Xác thực (JWT và refresh token) | An toàn | Access token là HS256 JWT stateless dùng chung khóa ký `JWT_SECRET`; refresh token được lưu tập trung trong PostgreSQL. |
| Đặt vé và tranh chấp ghế | An toàn với chiến lược ở DB | Dùng `PESSIMISTIC_LOCK` (mặc định), `UNIQUE_CONSTRAINT` hoặc `OPTIMISTIC_LOCK`. Không dùng `BOOKING_QUEUE` vì hàng đợi nằm trong bộ nhớ của từng JVM. |
| Migration database (Flyway) | An toàn | Flyway lấy khóa ở PostgreSQL nên nhiều instance khởi động cùng lúc không xung đột. |
| Tạo Admin mặc định (`ensureAdmin`) | An toàn | Đã bắt lỗi trùng email nếu nhiều instance cùng khởi tạo tài khoản Admin khi mới chạy. |
| Cache sơ đồ ghế phòng chiếu | Chấp nhận được | Sơ đồ ghế không đổi sau khi tạo, nên mỗi instance giữ một bản sao cục bộ giúp giảm tải database an toàn. |
| Observability (Prometheus) | Cần cập nhật | `prometheus.yml` trước đây cố định một đích `app:8080`, cần chuyển sang thu thập cả `app-1:8080` và `app-2:8080`. |

## Quyết định kiến trúc

Chạy hai instance stateless (`app-1` và `app-2`) đứng sau reverse proxy và load balancer Nginx trong Docker Compose:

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

### Cấu hình Nginx (`deploy/nginx/nginx.conf`)

Nginx phân phối request bằng thuật toán ít kết nối nhất (`least_conn`), ưu tiên instance khỏe mạnh đang xử lý ít kết nối nhất. Cách này phù hợp với hệ thống có độ trễ chênh lệch giữa thao tác duyệt lịch chiếu nhanh và thao tác đặt vé ghi xuống database.

Với failover thụ động, mỗi backend được phép lỗi 2 lần (`max_fails=2`) trước khi Nginx tạm ngưng gửi request trong 10 giây (`fail_timeout=10s`). Khi gặp lỗi kết nối, hết thời gian chờ hoặc mã lỗi cổng trung gian (502, 503, 504), cấu hình `proxy_next_upstream` tự chuyển request sang instance khỏe mạnh còn lại. Việc thử lại này an toàn cho lỗi kết nối và các thao tác idempotent.

Nginx chuyển tiếp tên host, IP thật của client (`X-Real-IP`, `X-Forwarded-For`) và giao thức (`X-Forwarded-Proto`), đồng thời giữ nguyên `X-Request-Id`. Proxy gắn thêm header phản hồi `X-Upstream-Addr` ghi địa chỉ backend đã phục vụ request để dễ kiểm chứng cân bằng tải và chuyển hướng lỗi. Ngoài ra, Nginx giữ sẵn tối đa 32 kết nối HTTP/1.1 tới upstream (`keepalive 32`) để giảm chi phí bắt tay TCP lặp lại.

### Cấu hình ứng dụng (`application.yml` và `Dockerfile`)

Spring Boot bật chế độ dừng mềm với thời gian chờ 20 giây để các request đặt vé hoặc thanh toán đang xử lý kịp hoàn tất trước khi tắt hẳn:

```yaml
server:
  shutdown: graceful
spring:
  lifecycle:
    timeout-per-shutdown-phase: 20s
```

Mỗi container chạy kiểm tra sức khỏe định kỳ mỗi 10 giây bằng `wget` (có sẵn trong Alpine Linux) tới `http://127.0.0.1:8080/actuator/health`. Chiến lược tranh chấp ghế mặc định giữ ở `PESSIMISTIC_LOCK` trên mọi instance.

### Cấu hình Docker Compose (`docker-compose.yml`)

Một khối cấu hình dùng chung (`x-app-common`) cung cấp thông tin build, image, biến môi trường và health check cho cả `app-1` lẫn `app-2`. Hai instance không mở cổng 8080 ra máy host mà chỉ nằm trong mạng nội bộ Docker. Nginx (`nginx:1.27-alpine`) là container duy nhất mở cổng `127.0.0.1:8080:80` và chỉ khởi động sau khi cả hai instance báo trạng thái khỏe mạnh (`service_healthy`).

### Cập nhật Observability (`observability/prometheus/prometheus.yml`)

Job thu thập `cinema-api` khai báo cả `app-1:8080` và `app-2:8080` để Prometheus theo dõi metric độc lập trên từng instance.

## Kiểm chứng

1. Cân bằng tải: chạy `docker compose up --build -d`, gửi nhiều request liên tiếp tới `GET http://127.0.0.1:8080/actuator/health` và kiểm tra header `X-Upstream-Addr` luân phiên giữa IP của `app-1` và `app-2`.
2. Chịu lỗi (failover): dừng `app-1` bằng `docker compose stop app-1`, tiếp tục gọi `GET /api/movies` và `GET /actuator/health` để xác nhận hệ thống vẫn trả `200 OK` qua `app-2`. Khởi động lại `app-1` bằng `docker compose start app-1`; sau 10 giây hồi phục, Nginx tự đưa `app-1` quay lại pool.
3. Tính đúng đắn xuyên instance: đăng nhập trên `app-1`, rồi dùng access token và refresh token vừa nhận để gọi API và đặt vé trên `app-2`, xác nhận trạng thái phiên hoạt động đồng nhất giữa hai instance.

## Đánh đổi

- Môi trường dev/demo cục bộ vẫn chỉ có một container Nginx. Ở production thực tế, tầng load balancer sẽ dùng dịch vụ đám mây có sẵn HA (như ALB, NLB hoặc Cloudflare).
- PostgreSQL vẫn là một nút primary duy nhất. Việc mở rộng database (read replica hoặc HA) nằm ngoài phạm vi ADR này.
- Không dùng `BOOKING_QUEUE` khi mở rộng ngang. Nếu muốn dùng hàng đợi đặt vé phân tán giữa nhiều instance, hệ thống cần chuyển sang message broker (như Redis, RabbitMQ hoặc Kafka) thay vì hàng đợi trong bộ nhớ.
