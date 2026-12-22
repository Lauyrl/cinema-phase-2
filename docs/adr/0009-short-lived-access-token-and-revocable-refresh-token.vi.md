# ADR 0009: Access token ngắn hạn và refresh token thu hồi được

[English](0009-short-lived-access-token-and-revocable-refresh-token.md) | Tiếng Việt

- Trạng thái: Proposed / Finalized for Implementation
- Ngày: 2026-12-08
- Liên quan: Vấn đề #3 (Không thu hồi được token), [ADR 0001](0001-framework-free-business-layer.vi.md)

## Bối cảnh

Hệ thống xác thực trong `TokenIssuer` và `AccountController` trước đó chỉ cấp một access token dạng HS256 JWT có hiệu lực 1 giờ:

- Chưa có cơ chế đăng xuất: client có thể xóa token phía mình, nhưng server vẫn chấp nhận token đó cho đến khi hết hạn.
- Nếu access token bị lộ, kẻ tấn công có thể mạo danh người dùng trong suốt 60 phút mà không có cách nào ngắt quyền truy cập.
- Khi người dùng đổi mật khẩu hoặc có dấu hiệu bất thường, các phiên đăng nhập cũ không thể bị vô hiệu hóa.

## Quyết định

Chuyển sang dùng access token sống ngắn kết hợp refresh token thu hồi được, tự xoay vòng sau mỗi lần làm mới và phát hiện dùng lại token cũ:

| Thành phần | Thiết kế chốt | Lý do |
|---|---|---|
| Access token | HS256 JWT stateless, mặc định sống 15 phút (cấu hình được qua biến môi trường) | Giữ nguyên tốc độ cho các API đọc vì request xác thực thông thường không cần truy vấn database. |
| Refresh token | Chuỗi ngẫu nhiên 256 bit mã hóa Base64 an toàn cho URL, mặc định sống 7 ngày | Chỉ lưu bản băm SHA-256 trong PostgreSQL để nếu lộ database cũng không lộ token dùng được. |
| Xoay vòng (rotation) | Mỗi lần gọi `POST /api/auth/refresh` sẽ thu hồi refresh token cũ và cấp cặp token mới | Rút ngắn thời gian sống thực tế của từng refresh token đơn lẻ. |
| Phát hiện dùng lại | Các token sinh ra từ cùng một lần đăng nhập chia sẻ mã chuỗi phiên (`family_id`). Gửi lại một token đã bị thu hồi sẽ thu hồi toàn bộ chuỗi đó | Phát hiện sớm tình huống token bị đánh cắp và dùng song song với chủ tài khoản. |
| Đăng xuất | `POST /api/auth/logout` kết thúc một phiên; `POST /api/auth/logout-all` kết thúc mọi phiên đang hoạt động của tài khoản | Đáp ứng cả nhu cầu đăng xuất một thiết bị lẫn khóa toàn bộ tài khoản. |

Lý do không chọn các phương án khác:

- Valet Key Pattern dùng để cấp quyền tạm thời truy cập thẳng vào dịch vụ lưu trữ ngoài (như S3 hoặc Blob storage), không giải quyết vòng đời phiên đăng nhập hay thu hồi JWT.
- Danh sách chặn JWT trên mỗi request (đối chiếu mã định danh `jti` của từng token) buộc mọi API có xác thực phải hỏi database hoặc Redis, làm mất tính stateless và tăng tải cho kịch bản `account` và `book`. (Vẫn có thể bổ sung Redis sau nếu thật sự cần thu hồi tức thì 0 giây.)

## Thiết kế theo từng lớp

Giải pháp tuân thủ [ADR 0001](0001-framework-free-business-layer.vi.md) và `ArchitectureTest` (ArchUnit): tầng `business` chỉ dùng JDK chuẩn và không import Spring hay JPA.

### Cơ sở dữ liệu (`V12__create_refresh_token.sql`)

```sql
CREATE TABLE refresh_token (
    id          UUID PRIMARY KEY,
    account_id  UUID        NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    family_id   UUID        NOT NULL,
    token_hash  VARCHAR(64) NOT NULL UNIQUE,
    created_at  TIMESTAMPTZ NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL,
    revoked_at  TIMESTAMPTZ NULL
);

CREATE INDEX idx_refresh_token_account_id ON refresh_token (account_id);
CREATE INDEX idx_refresh_token_family_id  ON refresh_token (family_id);
CREATE INDEX idx_refresh_token_expires_at ON refresh_token (expires_at);
```

Mỗi dòng đại diện cho một refresh token đã phát hành. Cột `token_hash` lưu chuỗi hex SHA-256 dài 64 ký tự của token gốc, `family_id` gom các token kế tiếp nhau thuộc cùng một lần đăng nhập, còn `revoked_at` để trống cho đến khi token bị xoay vòng hoặc đăng xuất. Một token chỉ hợp lệ khi chưa bị thu hồi (`revoked_at` rỗng) và chưa tới hạn (`expires_at` lớn hơn hiện tại).

### Tầng `business` (`vn.edu.uet.cinema.business.account`)

Mô hình nghiệp vụ tách riêng dữ liệu lưu trữ với chuỗi bí mật trả về cho client. `RefreshToken` giữ thông tin token (mã định danh, mã tài khoản, mã chuỗi phiên, bản băm SHA-256, thời điểm tạo, thời điểm hết hạn và thời điểm thu hồi) kèm các hàm kiểm tra đã thu hồi hoặc hết hạn. `IssuedRefreshToken` gói token gốc cùng bản ghi vừa lưu để tầng API chỉ thấy chuỗi bí mật đúng một lần lúc cấp phát.

`RefreshTokenRepository` khai báo các thao tác lưu trữ cần thiết: lưu token mới, tìm theo bản băm SHA-256, thu hồi nguyên tử chỉ khi token còn hiệu lực (`revokeIfActive`, tránh race condition khi hai request refresh chạy song song), thu hồi toàn bộ một chuỗi phiên, thu hồi mọi token đang hoạt động của một tài khoản và xóa các token đã hết hạn trước một mốc thời gian.

`RefreshTokenService` chứa toàn bộ quy tắc thuần JDK. Service sinh 32 byte ngẫu nhiên bằng `SecureRandom`, mã hóa Base64 an toàn cho URL không có ký tự đệm và băm bằng SHA-256. Mỗi lần đăng nhập tạo một chuỗi phiên mới. Thao tác xoay vòng token (`rotate`) đi qua năm bước:

1. Băm token gửi lên rồi tìm trong kho lưu trữ. Không tìm thấy thì ném `InvalidRefreshTokenException`, được ánh xạ thành HTTP `401 Unauthorized` dạng Problem Details.
2. Nếu token đã bị thu hồi trước đó, thu hồi cả chuỗi phiên (phát hiện dùng lại) rồi ném `InvalidRefreshTokenException`.
3. Nếu token đã hết hạn, ném `InvalidRefreshTokenException`.
4. Chạy cập nhật thu hồi có điều kiện (`revokeIfActive`). Nếu không dòng nào đổi vì có request song song dùng mất token đó trước, thu hồi cả chuỗi phiên rồi ném `InvalidRefreshTokenException`.
5. Đọc tài khoản tương ứng, lưu token thay thế trong cùng chuỗi phiên rồi trả về tài khoản cùng cặp token mới.

Đăng xuất một phiên (`revoke`) đánh dấu thu hồi nếu tìm thấy token đang hoạt động, còn không thì im lặng bỏ qua để không làm lộ token nào từng tồn tại. Đăng xuất mọi phiên (`revokeAll`) thu hồi toàn bộ token còn hiệu lực của tài khoản.

### Tầng `persistence` (`vn.edu.uet.cinema.persistence.account`)

`RefreshTokenEntity` ánh xạ bảng `refresh_token` sang JPA. `SpringDataRefreshTokenRepository` mở rộng `JpaRepository` với các câu lệnh cập nhật và xóa cho thu hồi có điều kiện một token, thu hồi theo chuỗi phiên, thu hồi theo tài khoản và dọn dữ liệu hết hạn. `JpaRefreshTokenRepository` đóng vai trò adapter cài đặt interface `RefreshTokenRepository` của tầng nghiệp vụ.

### Tầng `api` (`vn.edu.uet.cinema.api.account`)

`TokenIssuer` đọc thời hạn sống của access token từ cấu hình (`app.jwt.access-ttl`, mặc định 15 phút). `AccountController` cung cấp bốn endpoint liên quan đến token:

| Endpoint | Quyền truy cập | Dữ liệu gửi lên | Phản hồi | Hành vi |
|---|---|---|---|---|
| `POST /api/auth/login` | Public | Email và mật khẩu | `200 OK` gồm access token, refresh token, loại `"Bearer"` và thời hạn 900 giây | Xác thực người dùng và mở một chuỗi phiên đăng nhập mới. |
| `POST /api/auth/refresh` | Public | Refresh token | `200 OK` gồm access token mới, refresh token đã xoay vòng, loại `"Bearer"` và thời hạn 900 giây | Đổi refresh token hợp lệ lấy cặp mới; token sai, hết hạn hoặc bị dùng lại trả `401`. |
| `POST /api/auth/logout` | Public | Refresh token | `204 No Content` | Thu hồi phiên được gửi lên; gọi lặp lại với cùng token vẫn thành công. |
| `POST /api/auth/logout-all` | Cần xác thực (Bearer) | Trống | `204 No Content` | Thu hồi toàn bộ refresh token đang hoạt động của tài khoản hiện tại. |

### Tầng `config` (`vn.edu.uet.cinema.config`)

`SecurityConfig` tách `/api/auth/logout-all` sang yêu cầu đăng nhập thay vì nằm chung nhóm public `/api/auth/**`, còn đăng ký, đăng nhập, làm mới token và đăng xuất phiên đơn vẫn là public. `BusinessConfig` khởi tạo bean `RefreshTokenService` với các repository adapter và thời hạn sống của refresh token (`app.jwt.refresh-ttl`, mặc định 7 ngày).

## Luồng hoạt động

```mermaid
sequenceDiagram
    actor C as Client
    participant API as AccountController
    participant SVC as RefreshTokenService
    participant DB as PostgreSQL

    Note over C,DB: 1. Login
    C->>API: POST /api/auth/login (email, password)
    API->>SVC: issue(accountId, now)
    SVC->>DB: INSERT refresh_token (sha256(raw), family_id, exp=+7d)
    API-->>C: 200 { accessToken (15m), refreshToken (raw) }

    Note over C,DB: 2. Refresh + Rotation
    C->>API: POST /api/auth/refresh (refreshToken_1)
    API->>SVC: rotate(refreshToken_1, now)
    SVC->>DB: SELECT by sha256(refreshToken_1)
    SVC->>DB: UPDATE revoked_at = now WHERE id = ? AND revoked_at IS NULL
    SVC->>DB: INSERT refresh_token_2 (cùng family_id)
    API-->>C: 200 { accessToken_2 (15m), refreshToken_2 }

    Note over C,DB: 3. Reuse Detection (nếu refreshToken_1 bị dùng lại)
    C->>API: POST /api/auth/refresh (refreshToken_1)
    API->>SVC: rotate(refreshToken_1, now)
    SVC->>DB: SELECT -> thấy revoked_at != NULL
    SVC->>DB: UPDATE revoked_at = now WHERE family_id = ?
    API-->>C: 401 Problem Details

    Note over C,DB: 4. Logout
    C->>API: POST /api/auth/logout (refreshToken_2)
    API->>SVC: revoke(refreshToken_2, now)
    SVC->>DB: UPDATE revoked_at = now WHERE token_hash = ?
    API-->>C: 204 No Content
```

## Kiểm thử

Unit test trong `RefreshTokenServiceTest` chạy không cần Spring, kiểm tra bản băm lưu DB khác token gốc, đúng thời hạn sống, xoay vòng thu hồi token cũ nhưng giữ nguyên mã chuỗi phiên, dùng lại token đã thu hồi sẽ vô hiệu hóa cả chuỗi, token hết hạn hoặc không tồn tại ném `InvalidRefreshTokenException` và gọi đăng xuất nhiều lần vẫn thành công.

Integration test trong `AccountControllerIT` trên Testcontainers PostgreSQL kiểm tra trọn luồng đăng ký, đăng nhập, làm mới, gọi `/api/me` bằng token mới, đăng xuất rồi thử làm mới lại nhận `401`; kiểm tra `/api/auth/logout-all` bắt buộc có Bearer token; và giả lập hai luồng gọi làm mới đồng thời với cùng một token để chắc chắn tối đa một luồng thắng, luồng kia nhận `401` và cả chuỗi phiên bị thu hồi.

Cuối cùng, `ArchitectureTest` đảm bảo không vi phạm biên giới kiến trúc, `docs/openapi.json` được cập nhật cho các endpoint mới và `./mvnw verify` chạy contract test cùng toàn bộ bộ kiểm thử.

## Đánh đổi

- Access token cũ vẫn dùng được tối đa 15 phút sau khi đăng xuất cho đến khi tự hết hạn. Đổi lại, các API đọc và đặt vé giữ được hiệu năng stateless.
- Bảng `refresh_token` sẽ tăng dần theo thời gian; có thể chạy tác vụ dọn dẹp định kỳ để xóa các bản ghi đã hết hạn thông qua phương thức dọn dẹp của repository.
- Tên các trường cũ trong phản hồi của `/api/auth/login` (`accessToken`, `tokenType`, `expiresIn`) được giữ nguyên để không làm hỏng script k6 trong `loadtest/`; phản hồi chỉ bổ sung thêm trường `refreshToken`.
