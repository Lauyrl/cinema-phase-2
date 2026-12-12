# ADR 0009: Chốt giải pháp Short-lived Access Token + Revocable Refresh Token

- **Trạng thái:** Proposed / Finalized for Implementation
- **Ngày:** 2026-12-08
- **Liên quan:** Vấn đề #3 (Không thu hồi được token), [ADR 0001](0001-framework-free-business-layer.vi.md)

---

## 1. Bối cảnh & Vấn đề

Hiện tại, hệ thống xác thực trong `TokenIssuer` và `AccountController` chỉ phát hành một **Access Token (JWT HS256)** có thời hạn **1 giờ** (`TTL = Duration.ofHours(1)`):

- **Không có cơ chế Logout:** Người dùng đăng xuất ở client nhưng token vẫn còn hiệu lực trên server cho đến khi hết hạn.
- **Rủi ro khi lộ token:** Nếu Access Token bị đánh cắp, kẻ tấn công có toàn quyền sử dụng trong suốt 60 phút mà hệ thống không thể thu hồi.
- **Không thể thu hồi phiên tập trung:** Khi đổi mật khẩu hoặc phát hiện bất thường, không có cách vô hiệu hóa các phiên đăng nhập đang tồn tại.

---

## 2. Quyết định giải pháp

Áp dụng mô hình **Short-lived Access Token + Revocable Refresh Token (có Rotation & Reuse Detection)**:

| Thành phần | Thiết kế chốt | Ghi chú |
|---|---|---|
| **Access Token** | JWT HS256 (stateless), TTL mặc định **15 phút** (cấu hình qua env) | Giữ nguyên hiệu năng đọc ở mọi API; không cần query DB khi xác thực request thông thường. |
| **Refresh Token** | Chuỗi opaque ngẫu nhiên **256-bit** (Base64URL), TTL mặc định **7 ngày** | Lưu **SHA-256 hash** trong PostgreSQL, **không bao giờ lưu raw token**. |
| **Rotation** | Mỗi lần `POST /api/auth/refresh` sẽ thu hồi refresh token cũ và cấp cặp token mới | Giảm thiểu thời gian sống của một refresh token duy nhất. |
| **Reuse Detection** | Mỗi chuỗi đăng nhập gắn chung `family_id`. Nếu một refresh token **đã bị thu hồi** bị gửi lại, thu hồi toàn bộ `family_id` đó | Phát hiện sớm tình huống token bị đánh cắp và sử dụng song song. |
| **Logout** | `POST /api/auth/logout` (thu hồi phiên hiện tại) và `POST /api/auth/logout-all` (thu hồi toàn bộ phiên của tài khoản) | Đáp ứng đầy đủ nhu cầu đăng xuất 1 thiết bị và tất cả thiết bị. |

### Vì sao không chọn các phương án khác?
- **Valet Key Pattern:** Dùng để cấp quyền tạm thời truy cập trực tiếp tài nguyên/storage bên ngoài (S3/Blob), không giải quyết bài toán vòng đời phiên đăng nhập và thu hồi JWT.
- **JWT Denylist/Blacklist trên mọi request:** Buộc mọi API có xác thực phải truy vấn DB/Redis để kiểm tra `jti`, làm mất lợi thế stateless và tăng tải ở kịch bản `account` / `book`. *(Có thể bổ sung sau bằng Redis nếu yêu cầu thu hồi tức thì 0 giây).*

---

## 3. Thiết kế chi tiết theo kiến trúc phân lớp

Giải pháp tuân thủ nghiêm ngặt [ADR 0001](0001-framework-free-business-layer.vi.md) và `ArchitectureTest` (ArchUnit): lớp `business` **chỉ dùng JDK**, không import Spring/JPA.

### 3.1. Cơ sở dữ liệu (`V12__create_refresh_token.sql`)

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

- `token_hash`: lưu hex SHA-256 (64 ký tự) của raw refresh token.
- `revoked_at IS NULL` và `expires_at > now`: điều kiện token còn hợp lệ.

### 3.2. Lớp `business` (`vn.edu.uet.cinema.business.account`)

- **`RefreshToken` (record):** `(UUID id, UUID accountId, UUID familyId, String tokenHash, Instant createdAt, Instant expiresAt, Instant revokedAt)` kèm helper `isRevoked()` và `isExpiredAt(Instant now)`.
- **`IssuedRefreshToken` (record):** `(String rawToken, RefreshToken record)` — chỉ trả `rawToken` cho lớp `api` tại thời điểm phát hành.
- **`RefreshTokenRepository` (interface):**
  - `RefreshToken save(RefreshToken token)`
  - `Optional<RefreshToken> findByTokenHash(String tokenHash)`
  - `boolean revokeIfActive(UUID id, Instant now)` *(atomic update `WHERE id = ? AND revoked_at IS NULL` để chống race condition khi 2 request refresh chạy song song)*
  - `void revokeFamily(UUID familyId, Instant now)`
  - `void revokeAllByAccount(UUID accountId, Instant now)`
  - `int deleteExpiredBefore(Instant cutoff)`
- **`RefreshTokenService` (class thuần JDK):**
  - Sinh raw token bằng `SecureRandom` (32 bytes → Base64URL không padding) và hash bằng `MessageDigest.getInstance("SHA-256")`.
  - `issue(UUID accountId, Instant now)`: tạo `familyId` mới, lưu hash, trả về `IssuedRefreshToken`.
  - `rotate(String rawToken, Instant now)`:
    1. Hash `rawToken` và tìm trong `RefreshTokenRepository`. Không thấy → ném `InvalidRefreshTokenException` (HTTP `401`).
    2. Nếu `token.isRevoked()` → gọi `revokeFamily(token.familyId(), now)` (Reuse Detection) → ném `InvalidRefreshTokenException` (`401`).
    3. Nếu `token.isExpiredAt(now)` → ném `InvalidRefreshTokenException` (`401`).
    4. Gọi `revokeIfActive(token.id(), now)`: nếu trả về `false` (bị request song song dùng mất) → gọi `revokeFamily(token.familyId(), now)` → ném `InvalidRefreshTokenException` (`401`).
    5. Lấy `Account` qua `AccountRepository`, tạo `RefreshToken` mới cùng `familyId`, lưu DB và trả về `(Account, IssuedRefreshToken)`.
  - `revoke(String rawToken, Instant now)`: nếu tìm thấy và chưa revoked thì đánh dấu `revoked_at = now` (idempotent, không lộ thông tin token có tồn tại hay không).
  - `revokeAll(UUID accountId, Instant now)`: thu hồi toàn bộ refresh token đang hoạt động của `accountId`.
- **`InvalidRefreshTokenException`:** ngoại lệ domain mới, ánh xạ sang HTTP `401 Unauthorized` (RFC 9457 `application/problem+json`) trong `ApiExceptionHandler`.

### 3.3. Lớp `persistence` (`vn.edu.uet.cinema.persistence.account`)

- **`RefreshTokenEntity`:** JPA entity ánh xạ bảng `refresh_token`.
- **`SpringDataRefreshTokenRepository`:** mở rộng `JpaRepository<RefreshTokenEntity, UUID>`, bổ sung các `@Modifying @Query` cho `revokeIfActive`, `revokeFamily`, `revokeAllByAccount`, `deleteExpiredBefore`.
- **`JpaRefreshTokenRepository`:** adapter cài đặt `RefreshTokenRepository` của lớp `business`.

### 3.4. Lớp `api` (`vn.edu.uet.cinema.api.account`)

#### Cập nhật `TokenIssuer`
- Cho phép cấu hình `accessTokenTtl` qua `@Value("${app.jwt.access-ttl:PT15M}")` (mặc định 15 phút).

#### Hợp đồng API trong `AccountController`

| Endpoint | Auth | Request Body | Response | Mô tả |
|---|---|---|---|---|
| `POST /api/auth/login` | Public | `{ email, password }` | `200 OK`: `{ accessToken, refreshToken, tokenType: "Bearer", expiresIn: 900 }` | Đăng nhập, cấp cặp Access + Refresh Token. |
| `POST /api/auth/refresh` | Public | `{ refreshToken }` | `200 OK`: `{ accessToken, refreshToken, tokenType: "Bearer", expiresIn: 900 }` | Đổi Refresh Token lấy cặp token mới (Rotation). Lỗi trả `401`. |
| `POST /api/auth/logout` | Public | `{ refreshToken }` | `204 No Content` | Thu hồi Refresh Token hiện tại (idempotent). |
| `POST /api/auth/logout-all` | Authenticated (Bearer) | *(trống)* | `204 No Content` | Thu hồi toàn bộ Refresh Token của tài khoản hiện tại. |

### 3.5. Lớp `config` (`vn.edu.uet.cinema.config`)

- **`SecurityConfig.java`:**
  - Tách quyền cho `/api/auth/logout-all`: yêu cầu `.authenticated()` thay vì nằm trong `/api/auth/**` `.permitAll()`.
  - Các endpoint public: `/api/auth/register`, `/api/auth/login`, `/api/auth/refresh`, `/api/auth/logout`.
- **`BusinessConfig.java`:**
  - Wire bean `RefreshTokenService` với `RefreshTokenRepository`, `AccountRepository`, và `Duration refreshTtl` (cấu hình qua `${app.jwt.refresh-ttl:P7D}`).

---

## 4. Luồng hoạt động chính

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

---

## 5. Kế hoạch kiểm thử

1. **Unit tests (`RefreshTokenServiceTest` — không cần Spring):**
   - Cấp phát token mới: hash lưu DB khác raw token, đúng TTL.
   - Rotate thành công: token cũ bị revoke, token mới cùng `familyId`.
   - Reuse detection: dùng lại token đã bị revoke → toàn bộ family bị thu hồi, ném `InvalidRefreshTokenException`.
   - Token hết hạn hoặc không tồn tại → ném `InvalidRefreshTokenException`.
   - Logout idempotent (gọi 2 lần với cùng token vẫn thành công).
2. **Integration tests (`AccountControllerIT` với Testcontainers PostgreSQL):**
   - Full flow: `register` → `login` → `refresh` → dùng `accessToken` mới gọi `/api/me` → `logout` → gọi lại `refresh` nhận `401`.
   - `POST /api/auth/logout-all` yêu cầu Bearer token (`401` nếu thiếu) và vô hiệu hóa tất cả phiên của user.
   - Race condition: 2 luồng gọi `refresh` đồng thời với cùng 1 refresh token → tối đa 1 luồng thành công, luồng còn lại nhận `401` và family bị thu hồi.
3. **Architecture & Contract tests:**
   - `ArchitectureTest` pass (không vi phạm biên giới lớp).
   - Cập nhật `docs/openapi.json` và chạy contract test + `./mvnw verify`.

---

## 6. Rủi ro & Đánh đổi

- **Cửa sổ 15 phút sau logout:** Access Token cũ vẫn hợp lệ tối đa 15 phút cho đến khi hết hạn tự nhiên. Đây là đánh đổi có chủ đích để giữ hiệu năng stateless cho các API đọc/đặt vé.
- **Tích tụ bản ghi hết hạn:** Bảng `refresh_token` sẽ tăng dần theo thời gian; có thể bổ sung scheduled job dọn bản ghi `expires_at < now - 30d` (dùng `deleteExpiredBefore`).
- **Tương thích ngược với load test (`loadtest/`):** Trường `accessToken`, `tokenType`, `expiresIn` trong response của `/api/auth/login` giữ nguyên tên để không làm gãy script k6 hiện có; chỉ thêm trường `refreshToken`.
