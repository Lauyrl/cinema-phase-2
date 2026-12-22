# ADR 0011: Cổng thanh toán Pluggable (Mock và VNPay Sandbox), Idempotency và Refund Outbox

[English](0011-pluggable-payment-gateway-and-refund-outbox.md) | Tiếng Việt

- Trạng thái: Accepted
- Ngày: 2026-12-18
- Liên quan: Vấn đề #2 (Thanh toán giả lập), [ADR 0001](0001-framework-free-business-layer.vi.md), [ADR 0004](0004-seat-contention-via-unique-constraint-and-lazy-holds.vi.md), [ADR 0005](0005-showtime-cancellation-in-one-adapter-transaction.vi.md), [ADR 0010](0010-multi-instance-and-load-balancer.vi.md)

## Bối cảnh

Ở Phase 1, `POST /api/bookings/{id}/payment` cập nhật thẳng đơn đặt vé từ `PENDING` sang `CONFIRMED` trong database:

- Không có sổ cái giao dịch thanh toán, không mô phỏng được lỗi từ chối thẻ và không có khóa chống trùng khi người dùng gửi lại request.
- Chưa tích hợp cổng thanh toán thực tế (như VNPay Sandbox).
- Khi Admin hủy suất chiếu ([ADR 0005](0005-showtime-cancellation-in-one-adapter-transaction.vi.md)), trạng thái đơn chỉ chuyển thành `REFUNDED` trong database mà không gọi sang cổng thanh toán để hoàn tiền thật.
- Gọi HTTP sang cổng thanh toán ngay bên trong transaction hủy suất chiếu hoặc khi đang giữ khóa dòng sẽ nhanh chóng làm cạn HikariCP connection pool và phá vỡ tính nguyên tử.

## Quyết định kiến trúc

Áp dụng kiến trúc cổng thanh toán cắm rút được (pluggable) kết hợp khóa chống trùng (idempotency key) và transactional outbox cho hoàn tiền bất đồng bộ:

1. Tách port và adapter theo ADR 0001. Tầng `business.payment` thuần JDK định nghĩa `PaymentService` cùng các interface cho cổng thanh toán, xác minh chữ ký callback VNPay, lưu trữ giao dịch và lưu trữ hoàn tiền. Tầng `config.payment` cung cấp hai adapter:
   - `MockPaymentGateway` (bật khi `PAYMENT_PROVIDER=MOCK`, mặc định cho CI, Testcontainers và k6) xử lý đồng bộ để giữ tương thích với kịch bản load test `loadtest/k6/book.js` mà không cần internet. Client có thể truyền mã mô phỏng để thử các tình huống thẻ bị từ chối, không đủ số dư hoặc lỗi cổng thanh toán; các trường hợp này trả về HTTP `402 Payment Required` theo định dạng RFC 9457 Problem Details.
   - `VnPayPaymentGateway` (bật khi `PAYMENT_PROVIDER=VNPAY`) tạo URL thanh toán VNPay 2.1.0 có chữ ký HMAC-SHA512 và đặt hạn thanh toán của VNPay (`vnp_ExpireDate`) khớp với thời điểm hết Hold của đơn đặt vé. API khởi tạo trả về `202 Accepted` kèm URL chuyển hướng.
2. Xác nhận thanh toán VNPay bất đồng bộ qua IPN và đường dẫn quay về (Return URL).
   - `GET /api/payments/vnpay/ipn` (thông báo tức thì từ máy chủ VNPay) kiểm tra chữ ký HMAC-SHA512, đối chiếu số tiền VNPay gửi (`vnp_Amount`, đơn vị bằng 1/100 VND) với tổng tiền đơn đặt vé nhân 100, xử lý lặp lại an toàn theo bộ mã phản hồi chuẩn của VNPay (`00` là xác nhận thành công, `01` là không tìm thấy đơn, `02` là đơn đã xác nhận, `04` là sai số tiền, `97` là sai chữ ký), xác nhận đơn và lưu mã giao dịch cùng thời điểm thanh toán từ VNPay để phục vụ hoàn tiền về sau.
   - `GET /api/payments/vnpay/return` xác thực chữ ký để trình duyệt hiển thị kết quả cho người dùng mà không tự ý chốt đơn thay cho IPN.
   - Khi IPN về muộn (Hold đã hết hạn hoặc suất chiếu vừa bị hủy), hệ thống tự động ghi một yêu cầu hoàn tiền bù trừ vào bảng `payment_refund`.
3. Tách sổ cái thanh toán khỏi vòng đời xóa đơn Pending (ADR 0004). Hai bảng `payment_transaction` và `payment_refund` (`V14__create_payment_tables.sql`) lưu mã đơn đặt vé dạng giá trị thường, không gắn khóa ngoại vào bảng `booking`, để lịch sử tài chính vẫn còn nguyên sau khi Hold hết hạn hoặc bị bỏ bị xóa đi. Ràng buộc duy nhất ở database trên cột khóa chống trùng giúp cả request song song lẫn request tuần tự giữa nhiều instance (`app-1` và `app-2`) không bao giờ thu tiền hai lần.
4. Hoàn tiền bất đồng bộ bằng transactional outbox. Khi Admin hủy suất chiếu trong `JpaShowtimeRepository.cancel(...)`, cùng transaction đánh dấu `REFUNDED` sẽ chèn một dòng hoàn tiền chờ xử lý vào `payment_refund` cho mỗi đơn đã trả tiền (bỏ qua nếu trùng khóa chống trùng, đặt theo tiền tố hủy suất chiếu kèm mã đơn). Trên mỗi instance, `RefundOutboxWorker` lấy các khoản tới hạn bằng `SELECT ... FOR UPDATE SKIP LOCKED` kèm thời gian giữ lượt (lease) để nhiều worker không tranh nhau cùng một dòng. Khoản hoàn tiền lỗi được thử lại theo khoảng cách tăng dần cho tới giới hạn cấu hình; hết lượt thử thì chuyển sang `FAILED` và kích hoạt cảnh báo `PaymentRefundFailed` trên Prometheus.

## Hệ quả và đánh đổi

- Kiểm thử trên CI và load test k6 tiếp tục chạy ổn định với `PAYMENT_PROVIDER=MOCK`, không chịu giới hạn tần suất hay phụ thuộc internet tới VNPay Sandbox.
- Khi chuyển sang VNPay Sandbox chỉ cần cấu hình nhà cung cấp, mã merchant (`VNPAY_TMN_CODE`), khóa ký (`VNPAY_HASH_SECRET`), URL trả về (`VNPAY_RETURN_URL`) và mở public tunnel (như Cloudflare Tunnel, ngrok hoặc PaaS) trỏ tới `/api/payments/vnpay/ipn`.
- Mọi thao tác gọi mạng tới cổng thanh toán đều diễn ra bên ngoài database transaction, bảo toàn HikariCP connection pool và cơ chế khóa dòng của ADR 0004 và ADR 0005.
