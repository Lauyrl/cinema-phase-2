# Tối ưu tranh chấp ghế và các chiến lược đồng thời pluggable

[English](0008-seat-contention-optimizations-and-pluggable-strategies.md) | Tiếng Việt

## Bối cảnh

Trong capacity baseline của phase 1 ([loadtest-baseline.vi.md](../loadtest-baseline.vi.md)), hai kịch bản `contention` và `race` gãy ở mức 300-600 it/s (cao nhất giữ được 200-400 it/s) trong khi PostgreSQL tốn 51-149 s mỗi step chỉ để đọc ghế nào đã bị giữ (join bảng đơn đặt vé với bảng ghế đã đặt). Các lệnh insert thua race còn gây rollback toàn bộ transaction và quét lại toàn bộ ghế đã đặt của suất chiếu để tạo response `409` ([ADR 0004](0004-seat-contention-via-unique-constraint-and-lazy-holds.vi.md)). Bên cạnh đó, `JpaAuditoriumRepository` cũng đọc lại sơ đồ ghế bất biến của phòng chiếu ở mỗi request duyệt lịch chiếu và đặt vé.

## Quyết định

### Index và truy vấn trạng thái ghế nhẹ hơn (`V11` và `BookingEntityRepository`)

Migration `V11` thêm ba index và một cột đếm phiên bản để giảm chi phí truy vấn:

- Index có điều kiện cho các đơn đang hoạt động (`ix_booking_showtime_active`, chỉ lưu các đơn Pending và Confirmed theo suất chiếu kèm thời điểm hết hạn), giúp PostgreSQL bỏ qua dữ liệu cũ hoặc đã hoàn tiền khi kiểm tra ghế.
- Index bao phủ trên bảng ghế đã đặt (`ix_booked_seat_showtime_booking`, đánh theo suất chiếu và đơn đặt vé, lưu kèm mã ghế), cho phép truy vấn kiểm tra ghế trống đọc trực tiếp từ index.
- Index cho lịch sử đặt vé của khách hàng (`ix_booking_customer_created`, sắp xếp mới nhất trước) để tăng tốc phân trang.

Trong `BookingEntityRepository`, truy vấn kiểm tra ghế đã có người giữ (`findTakenSeatIds`) chỉ lọc đúng các ghế khách hàng yêu cầu thay vì quét toàn bộ suất chiếu. Truy vấn này vừa phục vụ bước chặn nhanh (fast-path) trước khi insert, vừa trả danh sách ghế trùng trong lỗi `409` theo đúng thứ tự người dùng gửi lên. Lệnh xóa Hold hết hạn cũng được tách khỏi một câu `OR` chung thành hai lệnh xóa riêng (một cho Hold cũ của chính khách hàng, một cho Hold cũ trên các ghế được chọn) để PostgreSQL tận dụng được index riêng cho từng trường hợp.

### Cache sơ đồ ghế phòng chiếu (`JpaAuditoriumRepository`)

Vì sơ đồ ghế không đổi sau khi tạo, `JpaAuditoriumRepository` lưu các đối tượng `Auditorium` bất biến trong một `ConcurrentHashMap` có giới hạn trên bộ nhớ. Khi xóa phòng chiếu thì xóa mục tương ứng trong cache, khi lưu thì cập nhật lại.

### Bốn chiến lược tranh chấp ghế chọn qua cấu hình

Cấu hình `app.booking.contention-strategy` quyết định cách điều phối các thao tác ghi đồng thời trên cùng một suất chiếu:

- `UNIQUE_CONSTRAINT`: kiểm tra nhanh trước, sau đó insert thẳng và để ràng buộc `UNIQUE(showtime_id, seat_id)` của PostgreSQL quyết định bên thắng, thử lại một lần nếu hai lệnh xóa Hold cũ bị deadlock. Đây là cách làm của phase 1 cộng thêm các tối ưu index và truy vấn mới.
- `PESSIMISTIC_LOCK` (mặc định): kiểm tra nhanh trước, sau đó xin PostgreSQL advisory lock phạm vi transaction (`pg_advisory_xact_lock`) cho các ghế được yêu cầu theo thứ tự mã ghế cố định. Trước khi insert, hệ thống kiểm tra lại danh sách ghế trống ngay dưới lock để loại bỏ rollback do trùng khóa và deadlock chéo ghế.
- `OPTIMISTIC_LOCK`: kiểm tra nhanh trước, sau đó tăng cột `version` của suất chiếu chỉ khi suất chiếu còn ở trạng thái lên lịch và phiên bản vẫn khớp với lúc vừa đọc. Nếu giao dịch khác đặt các ghế không trùng, hệ thống thử lại tối đa `app.booking.optimistic-max-retries` lần; nếu ghế cần đặt đã bị lấy thì trả nhanh `409`.
- `BOOKING_QUEUE`: kiểm tra nhanh trước, rồi đưa thao tác ghi vào nhóm executor đơn luồng có giới hạn dung lượng chia theo mã suất chiếu (`StripedBookingQueue`), tuần tự hóa các lượt ghi của cùng một suất chiếu ngay trong tiến trình ứng dụng trước khi chạm tới PostgreSQL.

### Telemetry và tương thích ngược

Để so sánh công bằng giữa các chiến lược, tầng lưu trữ đơn đặt vé xuất bốn metric Micrometer gắn nhãn theo tên chiến lược: số lượt bị từ chối sớm ở bước fast-path (`cinema.bookings.fastpath.rejected`), tổng số lần thử đặt vé phân theo kết quả (`cinema.bookings.contention.attempts`), số lần thử lại do deadlock hoặc xung đột phiên bản (`cinema.bookings.contention.retries`) và thời gian xử lý lưu đơn (`cinema.bookings.contention.duration`).

Hai bảng `booking` và `booked_seat` (cùng ràng buộc `UNIQUE(showtime_id, seat_id)`) vẫn là nguồn dữ liệu duy nhất, nên `loadtest/seed.sql` và mọi kiểm tra contract `409` Problem Details trong `loadtest/k6/lib/conflicts.js` tiếp tục chạy mà không cần sửa.

## Đo kiểm với k6

Để so sánh các chiến lược với baseline phase 1, chạy hai kịch bản `contention` và `race` kèm biến môi trường chọn chiến lược:

```bash
BOOKING_CONTENTION_STRATEGY=PESSIMISTIC_LOCK   # hoặc UNIQUE_CONSTRAINT, OPTIMISTIC_LOCK, BOOKING_QUEUE
```

## Hệ quả

- `PESSIMISTIC_LOCK` và `OPTIMISTIC_LOCK` an toàn khi chạy nhiều instance vì lock và bộ đếm phiên bản đều nằm ở PostgreSQL. `BOOKING_QUEUE` chỉ tuần tự hóa bên trong một JVM và vẫn dựa vào `UNIQUE(showtime_id, seat_id)` giữa các instance.
- `OPTIMISTIC_LOCK` tuần tự hóa các cập nhật đồng thời trên cùng một dòng suất chiếu, đánh đổi throughput khi đặt nhiều ghế trên một suất chiếu nóng để đổi lấy việc không tốn chi phí advisory lock.
