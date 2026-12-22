# Các cải tiến ở phase 2

[English](phase2-improvements.md) | Tiếng Việt

Phase 2 xử lý 10 vấn đề còn mở từ phase 1 và bổ sung một số cải tiến về vận hành, bảo mật ở tầng proxy và tối ưu truy vấn. Tài liệu này giải thích cách từng thay đổi hoạt động, design pattern được dùng và các đánh đổi đi kèm. Các quyết định kiến trúc chi tiết nằm trong [docs/adr/](adr/) (ADR 0008 đến 0011), còn kết quả chạy lại load test k6 nằm trong [docs/loadtest-phase2/compare.md](loadtest-phase2/compare.md).

## Migration schema và biên giới kiến trúc

Mọi module mới đều giữ nguyên kiến trúc phân lớp của [ADR 0001](adr/0001-framework-free-business-layer.vi.md): tầng `business` chỉ phụ thuộc JDK chuẩn và được kiểm tra tự động qua `ArchitectureTest` (ArchUnit). Sáu Flyway migration phục vụ cho các thay đổi ở phase 2:

| Migration | Nội dung và mục đích |
|---|---|
| `V10` | Tạo bảng nhật ký thao tác Admin kèm index sắp xếp mới nhất trước và index lọc theo người thực hiện. |
| `V11` | Thêm index cho các đơn đang hiệu lực và bảng ghế đã đặt (giúp kiểm tra ghế trống đọc trực tiếp từ index), index phục vụ phân trang lịch sử đặt vé của khách hàng và cột bộ đếm phiên bản trên suất chiếu để hỗ trợ khóa lạc quan. |
| `V12` | Tạo bảng refresh token chỉ lưu chuỗi băm, gom nhóm theo chuỗi phiên đăng nhập, kèm index tra cứu theo tài khoản, chuỗi phiên và thời điểm hết hạn. |
| `V13` | Thêm cờ đã xác minh email, chuỗi băm token xác minh và thời điểm hết hạn token vào bảng tài khoản. |
| `V14` | Tạo sổ cái giao dịch thanh toán và bảng hàng đợi hoàn tiền; đảm bảo khóa chống trùng và mã tham chiếu duy nhất, mỗi đơn chỉ có tối đa một giao dịch thành công và đánh index cho các khoản hoàn tiền tới hạn thử lại. |
| `V15` | Thêm ràng buộc duy nhất cho các mã băm xác minh email khác rỗng, index thời điểm hết hạn cho các đơn chờ thanh toán (phục vụ dọn dữ liệu nền) và index lọc suất chiếu còn hiệu lực theo phim và giờ bắt đầu. |

## Giải quyết 10 vấn đề từ phase 1

### 1. Giữ ghế mà không mua

Ở phase 1, mọi tài khoản vừa đăng ký đều tạo Hold được ngay, nên nhiều tài khoản rác có thể cùng giữ hết ghế của một suất chiếu mà không thanh toán. Phase 2 bắt buộc khách hàng xác minh email trước khi giữ ghế và bổ sung giới hạn tần suất theo IP cho thao tác giữ ghế cũng như gửi lại mã xác minh.

Tài khoản mới đăng ký mặc định ở trạng thái chưa xác minh. `EmailVerificationTokenGenerator` ở tầng `business` sinh một token ngẫu nhiên 32 byte mã hóa Base64 an toàn cho URL, có hiệu lực 15 phút. Cơ sở dữ liệu chỉ lưu chuỗi băm SHA-256 của token, kèm ràng buộc duy nhất trên các giá trị khác rỗng để tránh hai tài khoản trùng token.

Việc gửi token đi qua interface `VerificationEmailSender` của tầng `business`. Adapter hiện tại ghi log có cấu trúc và mặc định che token thật; chỉ khi bật biến `LOG_VERIFICATION_TOKEN=true` thì đường dẫn xác minh đầy đủ mới được in ra để phục vụ phát triển cục bộ. Trong các unit test không cần gửi email, `AccountService` dùng một bản cài đặt rỗng (no-op).

Hai endpoint public phụ trách luồng xác minh:

- `GET /api/auth/verify?token=...` băm token nhận được, kiểm tra tồn tại và còn hạn, đánh dấu tài khoản đã xác minh, xóa dữ liệu token rồi trả `204 No Content`. Token thiếu, sai hoặc hết hạn nhận `400`.
- `POST /api/auth/resend-verification` cấp token mới cho tài khoản chưa xác minh. Với mọi địa chỉ email hợp lệ, API luôn trả `204 No Content` bất kể email có tồn tại hay đã xác minh chưa, giúp kẻ xấu không dò được danh sách người dùng.

Trước khi kiểm tra ghế hay mở transaction ghi, `BookingService` từ chối khách hàng chưa xác minh với lỗi `409 Conflict` và tăng bộ đếm xung đột đặt vé theo lý do chưa xác minh email. Quy tắc cũ (mỗi khách hàng tối đa một đơn Pending còn hiệu lực) tiếp tục giữ nguyên bên cạnh hạn mức 20 lượt giữ ghế mỗi phút và 5 lượt gửi lại email xác minh mỗi phút trên mỗi IP.

Design pattern: Ports and Adapters (Dependency Inversion) để tách khâu gửi email khỏi nghiệp vụ, và Null Object cho bản sender rỗng khi kiểm thử.

### 2. Thanh toán giả lập

Ở phase 1, thanh toán chỉ chuyển thẳng đơn Pending sang Confirmed trong database nên không mô phỏng được lỗi thẻ, không chống trùng khi gửi lại request và hủy suất chiếu không hoàn tiền về cổng thanh toán. Phase 2 bổ sung tầng cổng thanh toán cắm rút được, sổ cái giao dịch bất biến và hàng đợi hoàn tiền bất đồng bộ ([ADR 0011](adr/0011-pluggable-payment-gateway-and-refund-outbox.vi.md)).

Tầng `business` định nghĩa `PaymentService` cùng các interface cho cổng thanh toán, bộ xác minh chữ ký callback VNPay và kho lưu giao dịch/hoàn tiền. Khi khởi động, tầng cấu hình đăng ký các cổng khả dụng và chọn cổng mặc định qua biến `PAYMENT_PROVIDER` (`MOCK` hoặc `VNPAY`):

- Chế độ giả lập (`MOCK`, mặc định) xử lý đồng bộ và trả `200 OK`, giữ tương thích với kịch bản load test đặt vé k6 mà không cần gọi ra ngoài. Request có thể gửi kèm mã mô phỏng lỗi (thẻ bị từ chối, không đủ số dư hoặc lỗi cổng thanh toán); mỗi trường hợp ghi nhận giao dịch thất bại và trả `402 Payment Required` theo định dạng RFC 9457 Problem Details.
- Cổng VNPay Sandbox (`VNPAY`) tạo URL thanh toán VNPay 2.1.0 có chữ ký HMAC-SHA512 và đặt hạn thanh toán khớp với thời điểm hết Hold. API khởi tạo trả `202 Accepted` kèm URL chuyển hướng. Việc chốt đơn diễn ra bất đồng bộ tại `GET /api/payments/vnpay/ipn` (thông báo tức thì từ VNPay): hệ thống kiểm tra chữ ký HMAC-SHA512, đối chiếu số tiền VNPay gửi (tính theo đơn vị nhân 100) với giá đơn đặt vé, bỏ qua đơn đã xử lý, lưu mã giao dịch và thời điểm thanh toán để phục vụ hoàn tiền rồi phản hồi theo các mã chuẩn của VNPay (thành công, không tìm thấy đơn, đơn đã xác nhận, sai số tiền hoặc sai chữ ký). Endpoint `GET /api/payments/vnpay/return` chỉ xác minh chữ ký để hiển thị kết quả cho trình duyệt mà không tự chốt đơn thay IPN.

Khách hàng xem lịch sử giao dịch và hoàn tiền của đơn tại `GET /api/bookings/{id}/payments`.

`POST /api/bookings/{id}/payment` nhận header tùy chọn `Idempotency-Key` (tối đa 128 ký tự, chặn trùng bằng ràng buộc duy nhất ở PostgreSQL). Gửi lại cùng khóa sẽ trả về đúng kết quả cũ; dùng lại khóa đó cho đơn hoặc khách hàng khác nhận `409 Conflict`. Nếu không truyền header này, hệ thống vẫn trả lại giao dịch đã thành công hoặc đang chờ của cùng nhà cung cấp; riêng khi các lần thử trước đều thất bại, service tự sinh khóa nội bộ mới để khách hàng có thể thử lại hoặc đổi cổng thanh toán mà không bị kẹt ở lỗi cũ.

Bảng giao dịch và bảng hoàn tiền lưu mã đơn đặt vé dạng giá trị thường, không gắn khóa ngoại tới bảng `booking`. Vì Hold hết hạn hoặc bị bỏ sẽ bị xóa hẳn ([ADR 0004](adr/0004-seat-contention-via-unique-constraint-and-lazy-holds.vi.md)), tách khóa ngoại giúp sổ cái tài chính tồn tại độc lập với vòng đời Hold. Một unique index có điều kiện đảm bảo mỗi đơn có tối đa một giao dịch thành công. Nếu giao dịch hoặc IPN về muộn sau khi Hold hết hạn, suất chiếu đã bị hủy hoặc bị thanh toán trùng, hệ thống tự tạo một yêu cầu hoàn tiền bù trừ để trả lại tiền cho khách.

Khi Admin hủy suất chiếu, repository adapter xóa các đơn Pending, chuyển các đơn Confirmed sang Refunded và chèn yêu cầu hoàn tiền cho từng đơn đã trả tiền trong cùng một transaction ([ADR 0005](adr/0005-showtime-cancellation-in-one-adapter-transaction.vi.md)), bỏ qua nếu khóa chống trùng đã tồn tại. Worker nền chạy mỗi 5 giây, nhận tối đa 20 khoản tới hạn bằng `SELECT ... FOR UPDATE SKIP LOCKED` kèm thời gian giữ lượt (lease) 60 giây để nhiều instance không xử lý trùng một dòng, rồi gọi HTTP sang cổng thanh toán bên ngoài transaction database nhằm tránh chiếm giữ connection. Khoản hoàn tiền lỗi sẽ được thử lại theo khoảng cách tăng dần (bắt đầu từ 30 giây, tối đa 1 giờ, tối đa 5 lần). Hết lượt thử, bản ghi chuyển sang trạng thái thất bại, tăng metric lỗi hoàn tiền và kích hoạt cảnh báo mức nghiêm trọng trên Prometheus.

Design pattern: Strategy và Ports and Adapters cho phép đổi cổng thanh toán, Transactional Outbox để xếp hàng hoàn tiền nguyên tử, Idempotent Receiver để retry an toàn và Compensating Transaction cho các khoản thanh toán muộn hoặc trùng.

### 3. Không thu hồi được token

Phase 1 chỉ phát hành một HS256 JWT hiệu lực 1 giờ và không hỗ trợ đăng xuất hay thu hồi. Phase 2 tách thành access token ngắn hạn (stateless) đi kèm refresh token có thể thu hồi ([ADR 0009](adr/0009-short-lived-access-token-and-revocable-refresh-token.vi.md)).

- Access token vẫn là HS256 JWT stateless nhưng rút ngắn từ 1 giờ xuống 15 phút (cấu hình được qua biến môi trường), nhờ đó các API đọc và đặt vé không cần truy vấn database để xác minh token.
- Refresh token là chuỗi ngẫu nhiên 256 bit mã hóa Base64 an toàn cho URL, mặc định sống 7 ngày. Database chỉ lưu chuỗi băm SHA-256 dài 64 ký tự kèm mã chuỗi phiên đăng nhập và thời điểm bị thu hồi.

Mỗi lần đăng nhập mở ra một chuỗi phiên mới. Khi client gọi `POST /api/auth/refresh`, service kiểm tra token có tồn tại, còn hạn và chưa bị thu hồi hay không, sau đó cập nhật thu hồi token cũ bằng một câu lệnh có điều kiện nguyên tử (chỉ thành công nếu token vẫn còn hiệu lực) rồi cấp token mới trong cùng chuỗi phiên. Nếu có ai dùng lại token đã bị thu hồi hoặc thua race giữa hai request refresh song song, toàn bộ chuỗi phiên đó bị thu hồi và trả `401`. Cơ chế này giảm thiểu rủi ro khi refresh token bị lộ và bị dùng song song với chủ tài khoản.

`POST /api/auth/logout` thu hồi một refresh token theo kiểu idempotent (gọi lặp lại vẫn trả `204 No Content`). `POST /api/auth/logout-all` yêu cầu access token hợp lệ và thu hồi toàn bộ phiên đang hoạt động của tài khoản đó. Đổi mật khẩu qua `POST /api/me/password` cũng thu hồi toàn bộ refresh token cũ.

Đánh đổi: access token đã cấp trước khi đăng xuất vẫn dùng được tối đa 15 phút cho tới khi tự hết hạn. Đổi lại, mọi request có xác thực thông thường không phải tốn thêm lượt tra cứu danh sách thu hồi trong database hay Redis.

Design pattern: Refresh Token Rotation kèm phát hiện dùng lại theo chuỗi phiên, Repository (Ports and Adapters) cho lưu trữ token và cập nhật có điều kiện nguyên tử để chặn race.

### 4. Không có rate limit

Khi chưa giới hạn tần suất, API đăng nhập dễ bị dò mật khẩu và mọi endpoint đều có nguy cơ bị dội request. Phase 2 thêm bộ giới hạn theo mô hình token-bucket dùng Bucket4j và Caffeine.

Mỗi client có một "xô token" với hạn mức request cố định mỗi phút và tự làm đầy sau mỗi chu kỳ. Các xô này nằm trong cache Caffeine giới hạn tối đa 100,000 mục và tự xóa sau 1 giờ không hoạt động, tránh phình bộ nhớ khi có lượng lớn địa chỉ IP khác nhau truy cập.

Bộ lọc rate limit được gắn trực tiếp vào filter chain của Spring Security ngay sau bước xác thực JWT (thay vì đăng ký thành servlet filter riêng) để chỉ chạy đúng một lần mỗi request và biết được tài khoản đang đăng nhập. Filter cắt bỏ tiền tố đường dẫn triển khai (nếu có) trước khi so khớp `/api/...` nên chạy nhất quán giữa test và thực tế. Bật cơ chế đọc header chuyển tiếp gốc trong Spring Boot giúp filter lấy đúng IP client do Nginx chuyển tới thay vì IP của container proxy.

Trang tài liệu Swagger/OpenAPI và endpoint kiểm tra sức khỏe được miễn giới hạn. Các route dưới `/api/**` áp dụng 5 mức:

| Phạm vi bảo vệ | Giới hạn |
|---|---|
| Đăng nhập (`POST /api/auth/login`) | 10 request mỗi phút trên mỗi IP |
| Gửi lại email xác minh (`POST /api/auth/resend-verification`) | 5 request mỗi phút trên mỗi IP |
| Các endpoint `/api/**` còn lại | 120 request mỗi phút trên mỗi IP |
| Tạo Hold giữ ghế (`POST /api/bookings`), áp thêm bên cạnh hạn mức IP chung | 20 request mỗi phút trên mỗi IP |
| Mọi request đã xác thực, áp theo từng tài khoản bên cạnh hạn mức IP | 90 request mỗi phút trên mỗi tài khoản |

Request vượt ngưỡng nhận `429 Too Many Requests` theo định dạng Problem Details kèm header `Retry-After: 60` yêu cầu đợi 60 giây.

Đánh đổi: các bucket nằm trong bộ nhớ của từng instance. Khi chạy hai instance sau Nginx, mỗi instance đếm hạn mức độc lập cho tới khi chuyển sang kho chia sẻ như Redis.

Design pattern: Chain of Responsibility (servlet filter trong chuỗi bảo mật) và Token Bucket.

### 5. Chỉ có một Admin

Phase 1 tạo đúng một Admin từ biến môi trường, đặt lại mật khẩu sau mỗi lần khởi động và không lưu vết thao tác. Phase 2 cho phép quản lý nhiều Admin, đổi mật khẩu lúc đang chạy và tra cứu nhật ký kiểm toán.

- Khi khởi động, ứng dụng chỉ tạo Admin mặc định nếu chưa có tài khoản Admin nào trong database. Mật khẩu đã đổi và các Admin tạo thêm đều được giữ qua các lần restart, và việc bắt lỗi trùng email đảm bảo nhiều instance khởi động song song không gây lỗi.
- `AdminAccountController` mở `GET /api/admin/admins` (phân trang) và `POST /api/admin/admins` (tạo tài khoản Admin đã xác minh sẵn email), cả hai chỉ dành cho vai trò Admin.
- `POST /api/me/password` cho phép mọi tài khoản đã đăng nhập đổi mật khẩu sau khi xác nhận mật khẩu hiện tại, đồng thời thu hồi toàn bộ refresh token cũ và ghi nhật ký nếu người đổi là Admin.
- Bảng audit log lưu người thực hiện, loại hành động (tạo, sửa, xóa phim và rạp; tạo hoặc xóa phòng chiếu; tạo, hủy hoặc xóa suất chiếu; tạo Admin mới; đổi mật khẩu Admin), loại và mã tài nguyên bị tác động, mô tả ngắn gọn và thời điểm. Admin xem lại theo thứ tự mới nhất trước qua `GET /api/admin/audit-logs`.

Design pattern: Audit Log (Activity Trail) và Repository (Ports and Adapters) cho lưu trữ nhật ký.

### 6. Tranh chấp ghế chỉ do database xử lý

Trong baseline phase 1 ([loadtest-baseline.vi.md](loadtest-baseline.vi.md)), hai kịch bản `contention` và `race` giữ được 200-400 it/s và tốn 51-149 s thời gian database mỗi step chỉ để đọc ghế đã đặt. Các lệnh insert thua race còn kéo theo rollback transaction và quét lại cả suất chiếu để trả lỗi `409`. Phase 2 vẫn giữ `UNIQUE(showtime_id, seat_id)` làm chốt chặn cuối cùng, đồng thời giảm chi phí truy vấn và hỗ trợ bốn chiến lược đồng thời cấu hình được ([ADR 0008](adr/0008-seat-contention-optimizations-and-pluggable-strategies.vi.md)).

Migration `V11` bổ sung ba hạng mục: một index có điều kiện chỉ bao gồm các đơn đang hiệu lực (Pending hoặc Confirmed) theo suất chiếu, một index bao phủ trên bảng ghế đã đặt (lưu kèm mã ghế để tránh đọc lại bảng gốc) và cột bộ đếm phiên bản trên suất chiếu cho khóa lạc quan.

Trong booking repository, truy vấn kiểm tra ghế trống nay chỉ lọc đúng các ghế khách hàng yêu cầu thay vì quét cả suất chiếu. Truy vấn này phục vụ cả bước chặn nhanh trước khi mở transaction ghi (từ chối sớm ghế đã có người giữ) lẫn danh sách ghế trùng trả về trong lỗi `409` theo đúng thứ tự client gửi lên. Lệnh xóa Hold hết hạn cũng được tách khỏi biểu thức `OR` thành hai lệnh riêng (một cho Hold cũ của chính khách hàng, một cho Hold cũ trên các ghế được chọn) để PostgreSQL dùng được index phù hợp cho từng lệnh.

Biến cấu hình chọn một trong bốn chiến lược trong `JpaBookingRepository`:

| Chiến lược | Cách điều phối ghi đồng thời | An toàn nhiều instance |
|---|---|---|
| Khóa bi quan bằng advisory lock (`PESSIMISTIC_LOCK`, mặc định) | Kiểm tra nhanh trước, sau đó xin PostgreSQL advisory lock phạm vi transaction cho từng cặp `(suất chiếu, ghế)` theo thứ tự mã ghế cố định, rồi kiểm tra lại trước khi insert để loại bỏ rollback do trùng khóa và deadlock chéo ghế. | Có |
| Ràng buộc duy nhất ở DB (`UNIQUE_CONSTRAINT`) | Kiểm tra nhanh trước, sau đó insert thẳng và để unique index của PostgreSQL quyết định bên thắng, thử lại một lần nếu deadlock khi xóa Hold cũ. | Có |
| Khóa lạc quan (`OPTIMISTIC_LOCK`) | Kiểm tra nhanh trước, sau đó tăng bộ đếm phiên bản trên dòng suất chiếu nếu còn khớp với giá trị vừa đọc. Nếu giao dịch khác đặt các ghế không trùng thì thử lại (mặc định tối đa 3 lần), còn nếu ghế cần đặt đã mất thì trả ngay `409`. Suất chiếu nóng sẽ cạnh tranh trên cùng một dòng suất chiếu. | Có |
| Hàng đợi trong bộ nhớ (`BOOKING_QUEUE`) | Kiểm tra nhanh trước, rồi đẩy thao tác ghi vào một trong 64 executor đơn luồng chọn theo mã suất chiếu (mỗi hàng đợi tối đa 256 tác vụ, timeout 2 giây) để tuần tự hóa theo suất chiếu trong JVM. | Chỉ một JVM (nhiều instance vẫn dựa vào ràng buộc duy nhất ở DB) |

Repository xuất các metric gắn nhãn theo chiến lược: số request bị chặn sớm ở bước fast-path, tổng số lần thử đặt vé theo kết quả, số lần retry (do deadlock hoặc xung đột phiên bản) và thời gian xử lý lưu đơn. Trên Kaggle phase 2, `contention` tăng từ 200 / 400 it/s lên 800 / 600 it/s và `race` tăng từ 200 / 300 it/s lên 600 / 600 it/s.

Design pattern: Strategy để đổi thuật toán đồng thời, Fast-Path Guard, Deterministic Lock Ordering, Optimistic Concurrency Control và Striped Executor Queue.

### 7. Sơ đồ ghế bị đọc lại ở mỗi request

Sơ đồ ghế của phòng chiếu không đổi sau khi tạo, nhưng truy vấn đọc ghế theo phòng lại chiếm nhiều thời gian nhất trong kịch bản `browse` ở phase 1.

`JpaAuditoriumRepository` nay lưu đối tượng `Auditorium` bất biến của tầng `business` trong cache Caffeine giới hạn tối đa 100 phòng và tự xóa sau 2 giờ không truy cập. Tạo hoặc sửa phòng sẽ cập nhật cache, còn xóa phòng sẽ hủy mục cache tương ứng để không bao giờ trả dữ liệu cũ.

Hàm đọc cố ý bỏ annotation `@Transactional` và chỉ mở một transaction chỉ đọc theo cách lập trình (programmatic) khi không tìm thấy dữ liệu trong cache. Khi cache hit, dữ liệu được trả thẳng từ bộ nhớ mà không mượn connection của HikariCP hay gửi `BEGIN READ ONLY` xuống PostgreSQL. Trong load test phase 2, câu SQL đọc sơ đồ ghế không còn nằm trong nhóm top SQL của `browse` và `book`.

Design pattern: Cache-Aside và mở transaction chỉ đọc theo kiểu lười (chỉ khi cache miss).

### 8. Chỉ một instance

Phase 1 chỉ chạy một container gắn thẳng vào cổng 8080 của máy host, tạo ra điểm lỗi đơn và không có cơ chế dừng mềm. Phase 2 triển khai hai instance stateless đứng sau Nginx ([ADR 0010](adr/0010-multi-instance-and-load-balancer.vi.md)).

Trong `docker-compose.yml`, `app-1` và `app-2` dùng chung phần cấu hình mẫu, chỉ nằm trong mạng nội bộ Docker (không mở cổng ra host) và kiểm tra sức khỏe bằng `wget` vào `/actuator/health`. Nginx là cổng vào duy nhất trên host (mặc định cổng 8080) và có endpoint kiểm tra riêng tại `/nginx-health`.

Nginx phân phối request tới instance khỏe mạnh đang ít kết nối hoạt động nhất (`least_conn`). Nếu một instance lỗi 2 lần liên tiếp, Nginx tạm loại nó khỏi pool trong 10 giây và chuyển các request đủ điều kiện sang instance còn lại. Kết nối HTTP/1.1 giữ sẵn (tối đa 32 socket) giúp giảm chi phí mở kết nối TCP, các header chuyển tiếp giữ nguyên IP và giao thức gốc của client, còn header phản hồi ghi địa chỉ upstream giúp kiểm chứng việc cân bằng tải và chuyển hướng lỗi. Spring Boot bật dừng mềm với thời gian chờ tối đa 20 giây để các giao dịch đặt vé hoặc thanh toán đang dở hoàn tất trước khi container tắt.

Các thành phần dùng chung đều an toàn khi chạy nhiều instance: JWT dùng chung khóa ký, refresh token lưu ở PostgreSQL, tranh chấp ghế mặc định dùng advisory lock của PostgreSQL, Flyway tự khóa migration trong database, bước tạo Admin mặc định chịu được race lúc khởi động, worker hoàn tiền bỏ qua dòng đang bị instance khác giữ, dọn dẹp nền dùng advisory lock và Prometheus thu thập metric của cả hai instance.

Đánh đổi: Docker Compose vẫn chạy một container Nginx và một PostgreSQL primary. Triển khai production có độ sẵn sàng cao sẽ đặt load balancer đám mây và cụm database có replication bao quanh cùng tầng ứng dụng stateless này.

Design pattern: Reverse Proxy / Load Balancer kèm failover thụ động, Shared-Nothing Stateless Tier và Graceful Shutdown.

### 9. Observability còn mỏng

Phase 1 chỉ có endpoint kiểm tra sức khỏe và các metric mặc định. Phase 2 bổ sung log có cấu trúc, gắn mã tương quan request, metric nghiệp vụ, tracing phân tán, dashboard và bộ quy tắc cảnh báo.

- Log có cấu trúc: console mặc định xuất ECS JSON để công cụ thu thập log đánh chỉ mục trường dữ liệu trực tiếp mà không cần viết regex.
- Tương quan request: một servlet filter ưu tiên cao kiểm tra header `X-Request-Id` từ client (hoặc tự sinh UUID nếu thiếu, quá dài hoặc có ký tự điều khiển), gắn vào ngữ cảnh log (MDC) và trả lại trong response. Một MVC interceptor gắn thêm mã tài khoản đã đăng nhập trong suốt thời gian chạy controller rồi dọn sạch khi xong. Khi bật tracing, OpenTelemetry tự chèn mã trace và span vào log.
- Metric Prometheus (tại `/actuator/prometheus`, đã bật histogram độ trễ HTTP):
  - Nhóm vòng đời đặt vé đếm số đơn giữ ghế mới, tổng số ghế được giữ, đơn đã thanh toán, đơn bị bỏ và các lượt xung đột phân loại theo nguyên nhân (chưa xác minh email, ghế đã có người giữ, Hold hết hạn...).
  - Nhóm tranh chấp ghế theo dõi số lần retry deadlock, số lượt bị chặn sớm ở fast-path, số lần thử theo chiến lược và kết quả, số lần retry và thời gian lưu đơn.
  - Nhóm thanh toán và hoàn tiền đếm số giao dịch khởi tạo, thành công, thất bại theo cổng và lý do lỗi, cùng số lượt xếp hàng, thành công và thất bại của hoàn tiền.
- Tracing và stack cục bộ: chạy Docker Compose kèm profile `observability` và bật tracing sẽ khởi động Prometheus (cổng 9090), Grafana Tempo (cổng 3200, nhận trace qua OTLP) và Grafana (cổng 3000) đã nạp sẵn datasource cùng dashboard tổng quan.
- Cảnh báo: 7 quy tắc Prometheus giám sát tình trạng mất kết nối tới instance API, tỉ lệ lỗi HTTP 5xx vượt 1%, độ trễ p95 của API đặt vé vượt 500 ms, luồng chờ connection database quá 2 phút, xung đột đặt vé vượt 5 lượt/giây, tỉ lệ lỗi thanh toán vượt 10% và bất kỳ khoản hoàn tiền nào thất bại vĩnh viễn cần can thiệp thủ công.

Design pattern: Ports and Adapters kèm Null Object cho metric nghiệp vụ, cùng servlet filter và MVC interceptor cho ngữ cảnh request dùng chung.

### 10. Không phân trang

Ở phase 1, API liệt kê phim, rạp và đơn đặt vé trả toàn bộ dữ liệu trong một mảng. Phase 2 áp dụng phân trang thống nhất đánh số từ 1 cho năm endpoint danh sách.

Tầng `business` định nghĩa record `PageResult` thuần JDK chứa danh sách phần tử trang hiện tại, số trang (từ 1), kích thước trang, tổng số phần tử và tổng số trang. Các hàm chuẩn hóa tự đưa số trang về tối thiểu 1, kích thước mặc định 20 và tối đa 100, đồng thời hỗ trợ chuyển đổi dữ liệu mà không kéo kiểu `Page` của Spring Data vào tầng nghiệp vụ. Tầng `api` phản chiếu cấu trúc đó qua `PageResponse`.

Các persistence adapter đổi số trang từ 1 sang chỉ số từ 0 của Spring Data và thêm tiêu chí sắp xếp phụ ổn định (ví dụ thời gian tạo giảm dần và mã tăng dần cho đơn đặt vé và nhật ký Admin) để dữ liệu không nhảy giữa các trang khi trùng thời điểm. Năm endpoint đã phân trang gồm:

- `GET /api/movies`
- `GET /api/cinemas`
- `GET /api/bookings`
- `GET /api/admin/audit-logs`
- `GET /api/admin/admins`

Design pattern: Value Object / Pagination Wrapper giúp giữ hợp đồng phân trang rõ ràng qua các layer.

## Các cải tiến ngoài 10 vấn đề trên

Ngoài 10 mục trong bảng phase 1, phase 2 có thêm bốn thay đổi sau.

### Dọn dữ liệu nền an toàn cho nhiều instance

Refresh token hết hạn và các Hold quá hạn không ai động tới trước đây nằm lại trong PostgreSQL cho tới khi được chạm tới hoặc dọn tay. Tác vụ dọn dẹp định kỳ (`HousekeepingRunner`) nay chạy mặc định mỗi 5 phút.

Mỗi lượt chạy mở một transaction và thử lấy advisory lock không chặn của PostgreSQL. Nếu instance khác đang giữ khóa cho chu kỳ này, instance còn lại thoát ngay mà không làm trùng việc. Instance giữ được khóa sẽ xóa các refresh token quá hạn lưu trữ 1 ngày và các đơn Pending đã quá hạn thêm 5 phút ân hạn, tận dụng index `V15` trên cột thời điểm hết hạn.

Design pattern: Distributed Lock bằng PostgreSQL advisory lock.

### Khử N+1 query và bổ sung index

Trước đây, liệt kê phòng chiếu của một rạp gây N+1 query vì tải kèm danh sách ghế của từng phòng. `AuditoriumEntityRepository` nay chiếu thẳng sang record `AuditoriumSummary` chỉ chứa thông tin tóm tắt của phòng trong một câu SQL duy nhất cho `GET /api/cinemas/{id}/auditoriums`.

Với danh sách đơn đặt vé có phân trang, cấu hình gom lô của Hibernate (`@BatchSize` bằng 50) đọc ghế đã đặt theo từng nhóm thay vì gửi một câu SQL cho mỗi đơn. Migration `V15` còn thêm index cho các suất chiếu đang hiệu lực lọc theo phim và giờ bắt đầu, cùng ràng buộc duy nhất cho mã băm token xác minh email khác rỗng.

Design pattern: Read Model / Projection DTO và Batch Fetching.

### Gia cố Nginx và cấu hình triển khai

Nginx chặn truy cập từ bên ngoài vào `/actuator/` với mã `403`, chỉ giữ lại `/actuator/health`; Prometheus vẫn thu thập metric nội bộ trực tiếp từ hai instance qua mạng Docker. Proxy ẩn phiên bản server, giới hạn body tối đa 1 MB, nén gzip cho phản hồi JSON/text lớn hơn 1 KB và thêm các header bảo mật ngăn trình duyệt đoán sai kiểu nội dung, chống nhúng khung hình và ẩn nguồn điều hướng.

Cấu hình đọc header chuyển tiếp gốc giúp Spring Security và bộ giới hạn tần suất nhận đúng IP và giao thức client qua Nginx. `docker-compose.yml` cũng tách cổng host của ứng dụng và database thành biến môi trường thay vì cố định.

### So sánh kết quả load test phase 2

Kết quả chạy lại bộ kịch bản k6 trên Kaggle so với baseline phase 1 (chi tiết và biểu đồ trong [docs/loadtest-phase2/compare.md](loadtest-phase2/compare.md)):

| Kịch bản | Baseline (Lần 1 / Lần 2) | Phase 2 (Lần 1 / Lần 2) | Ghi chú |
|---|---:|---:|---|
| `account` | 1,200 / 1,200 it/s | 800 / 1,200 it/s | Lần 1 trượt ngưỡng `p95 <= 200 ms` ở mức 1,200 it/s (221.9 ms); lần 2 giữ được ở 126.9 ms |
| `browse` | 400 / 400 it/s | 400 / 400 it/s | CPU của k6 chạm 93-94% ở mức 600 it/s; SQL đọc sơ đồ ghế đã rời nhóm top SQL |
| `book` | 50 / none | 75 / 75 it/s | Cao hơn dù có thêm thao tác ghi sổ cái thanh toán |
| `contention` | 200 / 400 it/s | 800 / 600 it/s | Cao hơn 1.5x-4x nhờ index mới và cache phòng chiếu |
| `race` | 200 / 300 it/s | 600 / 600 it/s | Cao hơn 2x-3x |

## Tổng hợp design pattern được dùng ở phase 2

| Design pattern | Nơi áp dụng | Vấn đề giải quyết |
|---|---|---|
| Ports and Adapters (Dependency Inversion) | Gửi email xác minh, cổng thanh toán, lưu token/nhật ký, báo cáo metric | Giữ tầng `business` không phụ thuộc Spring, JPA hay HTTP client |
| Strategy | Điều phối tranh chấp ghế và chọn cổng thanh toán | Đổi thuật toán đồng thời hoặc nhà cung cấp thanh toán bằng cấu hình |
| Transactional Outbox | Hủy suất chiếu ghi yêu cầu hoàn tiền cho worker nền xử lý | Đảm bảo xếp hàng hoàn tiền nguyên tử mà không gọi API ngoài trong DB transaction |
| Idempotent Receiver | Khóa chống trùng thanh toán/hoàn tiền và đăng xuất phiên đơn | Giúp retry qua mạng an toàn trên nhiều instance |
| Compensating Transaction | Tự hoàn tiền khi giao dịch hoặc IPN về muộn sau khi Hold hết hạn hoặc suất chiếu bị hủy | Tránh thu tiền khách khi không còn xác nhận được vé |
| Cache-Aside kèm lazy transaction | Cache sơ đồ ghế phòng chiếu | Bỏ truy vấn đọc ghế lặp lại và không mượn connection DB khi cache hit |
| Token Bucket | Giới hạn tần suất bằng Bucket4j và Caffeine | Làm mượt lưu lượng đột biến và áp hạn mức mỗi phút với bộ nhớ có trần |
| Chain of Responsibility | Filter giới hạn tần suất, filter mã request và interceptor mã người dùng | Áp quy tắc cắt luồng và gắn ngữ cảnh log tập trung ngoài controller |
| Distributed Lock (Advisory Lock) | Dọn dữ liệu nền và khóa ghế bi quan | Đồng bộ tác vụ định kỳ và ghi ghế xuyên instance qua PostgreSQL |
| Optimistic Concurrency Control | Chiến lược đếm phiên bản trên suất chiếu | Phát hiện cập nhật chồng lấn mà không giữ advisory lock |
| Striped Executor Queue | Các nhóm executor đơn luồng theo suất chiếu | Tuần tự hóa ghi đặt ghế cùng suất chiếu trong một JVM |
| Null Object | Sender email rỗng và bộ metric rỗng mặc định | Giữ unit test gọn gàng, không cần kiểm tra null trong code nghiệp vụ |
| Audit Log | Theo dõi và API tra cứu thao tác Admin | Lưu vết trách nhiệm cho thay đổi danh mục và bảo mật tài khoản Admin |
| Read Projection và Batch Fetching | Tóm tắt phòng chiếu và đọc ghế đã đặt theo lô | Khử N+1 query ở các API danh sách |
| Value Object / Pagination Wrapper | Kết quả phân trang thuần JDK và DTO phản hồi API | Chuẩn hóa phân trang mà không lộ kiểu Spring Data ra tầng nghiệp vụ |
