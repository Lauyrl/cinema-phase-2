# ADR 0011: Cổng thanh toán Pluggable (Mock + VNPay Sandbox), Idempotency và Refund Outbox

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-18
- **Liên quan:** Vấn đề #2 (Thanh toán giả lập), [ADR 0001](0001-framework-free-business-layer.vi.md), [ADR 0004](0004-seat-contention-via-unique-constraint-and-lazy-holds.vi.md), [ADR 0005](0005-showtime-cancellation-in-one-adapter-transaction.vi.md), [ADR 0010](0010-multi-instance-and-load-balancer.vi.md)

---

## 1. Bối cảnh & Vấn đề

Ở Phase 1, `POST /api/bookings/{id}/payment` chỉ cập nhật thẳng trạng thái đơn đặt vé từ `PENDING` sang `CONFIRMED` trong database:
- Không có giao dịch thanh toán, không thể mô phỏng lỗi từ chối thẻ hoặc kiểm soát retry bằng `Idempotency-Key`.
- Không tích hợp được cổng thanh toán thật (VNPay Sandbox).
- Khi Admin hủy suất chiếu ([ADR 0005](0005-showtime-cancellation-in-one-adapter-transaction.vi.md)), trạng thái đơn chỉ chuyển thành `REFUNDED` trong DB mà không có cơ chế hoàn tiền thực tế tới cổng thanh toán.
- Ngược lại, nếu gọi HTTP sang cổng thanh toán trực tiếp trong transaction hủy suất chiếu hoặc khi giữ lock DB sẽ làm cạn kiệt HikariCP connection pool và phá vỡ tính nguyên tử.

---

## 2. Quyết định kiến trúc

Áp dụng mô hình **Hybrid Pluggable Payment Gateway** kết hợp **Idempotency** và **Transactional Outbox cho hoàn tiền**:

1. **Tách Port/Adapter tuân thủ ADR 0001:**
   - Lớp `business.payment` thuần JDK định nghĩa `PaymentGateway`, `VnPayCallbackVerifier`, `PaymentRepository`, `PaymentRefundRepository`, và `PaymentService`.
   - Hai adapter ở lớp `config.payment`:
     - `MockPaymentGateway` (`PAYMENT_PROVIDER=MOCK`, mặc định cho CI/Testcontainers/k6): xử lý đồng bộ, giữ nguyên tương thích 100% với kịch bản load test `loadtest/k6/book.js`, đồng thời hỗ trợ `simulationToken` (`DECLINED`, `INSUFFICIENT_FUNDS`, `GATEWAY_ERROR`) trả về HTTP `402 Payment Required` (RFC 9457).
     - `VnPayPaymentGateway` (`PAYMENT_PROVIDER=VNPAY`): sinh URL thanh toán VNPay 2.1.0 có chữ ký `HMAC-SHA512` và `vnp_ExpireDate` khớp với `booking.expiresAt()`, trả về `202 Accepted` kèm `paymentUrl`.
2. **Xác thực bất đồng bộ qua IPN & Return URL:**
   - `GET /api/payments/vnpay/ipn`: xác thực chữ ký `HMAC-SHA512`, kiểm tra số tiền (`vnp_Amount == amount * 100`), xử lý idempotent (`RspCode: 00 / 01 / 02 / 04 / 97`), xác nhận đơn và lưu `vnp_TransactionNo`, `vnp_PayDate` phục vụ hoàn tiền.
   - `GET /api/payments/vnpay/return`: xác thực chữ ký để hiển thị kết quả cho trình duyệt (không tự ý chốt đơn thay IPN).
   - Khi IPN về muộn (Hold đã hết hạn hoặc suất chiếu vừa bị hủy), hệ thống tự động ghi một bản ghi **compensating refund** vào `payment_refund`.
3. **Sổ cái thanh toán tách khỏi vòng đời xóa Pending Booking (ADR 0004):**
   - Bảng `payment_transaction` và `payment_refund` (`V14__create_payment_tables.sql`) lưu `booking_id` dạng tham chiếu logic (không gắn FK `ON DELETE CASCADE/RESTRICT` vào `booking`) để lịch sử tài chính tồn tại độc lập với việc xóa Hold hết hạn.
   - Cột `idempotency_key` có ràng buộc `UNIQUE` ở DB đảm bảo cả retry đồng thời lẫn retry tuần tự trên nhiều instance (`app-1`, `app-2`) không bao giờ thu tiền trùng.
4. **Hoàn tiền bất đồng bộ bằng Transactional Outbox + `SKIP LOCKED`:**
   - Khi Admin hủy suất chiếu trong `JpaShowtimeRepository.cancel(...)`, cùng 1 transaction đánh dấu `REFUNDED` sẽ `INSERT ... ON CONFLICT DO NOTHING` vào bảng `payment_refund` với `idempotency_key = 'refund:showtime-cancel:' || booking_id`.
   - `RefundOutboxWorker` trên các instance dùng `SELECT ... FOR UPDATE SKIP LOCKED` để nhận lô refund tới hạn với lease time và retry theo exponential backoff (tối đa `maxAttempts`, sau đó đánh dấu `FAILED` và bắn alert Prometheus `PaymentRefundFailed`).

---

## 3. Hệ quả & Đánh đổi

- Các test hiệu năng k6 và CI tiếp tục chạy ổn định với `PAYMENT_PROVIDER=MOCK` mà không bị giới hạn rate limit hay phụ thuộc internet tới VNPay Sandbox.
- Chuyển sang VNPay Sandbox chỉ cần cấu hình `PAYMENT_PROVIDER=VNPAY`, `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET`, `VNPAY_RETURN_URL` và mở public tunnel (Cloudflare Tunnel / ngrok / PaaS) trỏ tới `/api/payments/vnpay/ipn`.
- Mọi thao tác mạng tới cổng thanh toán đều thực hiện **ngoài DB transaction**, bảo toàn connection pool và khóa dòng của ADR 0004/0005.
