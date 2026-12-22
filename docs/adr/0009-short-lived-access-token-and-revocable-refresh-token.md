# ADR 0009: Short-lived access token and revocable refresh token

English | [Tiếng Việt](0009-short-lived-access-token-and-revocable-refresh-token.vi.md)

- Status: Proposed / Finalized for Implementation
- Date: 2026-12-08
- Related: Issue #3 (Tokens can't be revoked), [ADR 0001](0001-framework-free-business-layer.md)

## Context

Authentication in `TokenIssuer` and `AccountController` previously issued only a single HS256 JWT access token valid for 1 hour:

- There was no logout flow: a client could delete its token locally, yet the server kept accepting it until expiry.
- If an access token leaked, an attacker could impersonate the user for up to 60 minutes with no way to cut off access.
- On password changes or suspicious activity, existing login sessions could not be invalidated.

## Decision

Switch to a short-lived access token paired with a revocable refresh token that rotates on every use and detects token reuse:

| Component | Chosen design | Why |
|---|---|---|
| Access token | Stateless HS256 JWT, defaulting to a 15-minute lifetime (configurable via environment variable) | Keeps read performance unchanged across APIs because normal authenticated requests need no database lookup. |
| Refresh token | Random 256-bit opaque string encoded in URL-safe Base64, defaulting to a 7-day lifetime | Stored only as a SHA-256 hash in PostgreSQL so a database leak never exposes usable tokens. |
| Rotation | Each `POST /api/auth/refresh` call revokes the presented refresh token and returns a fresh pair | Keeps the active window of any individual refresh token short. |
| Reuse detection | Every token produced from one login shares a session family identifier (`family_id`). Replaying a revoked token revokes that entire family | Catches stolen tokens used in parallel with the legitimate user. |
| Logout | `POST /api/auth/logout` ends one session; `POST /api/auth/logout-all` ends every active session for the account | Covers both single-device sign-out and full account lockdown. |

Why other options were rejected:

- The Valet Key pattern grants temporary direct access to external storage (such as S3 or Blob storage) and does not solve session lifetime or JWT revocation.
- Checking a per-request JWT denylist (matching each token's unique JWT ID, `jti`) forces every authenticated endpoint to hit a database or Redis, giving up statelessness and adding load to the `account` and `book` scenarios. A Redis denylist remains an option later if instant 0-second revocation is ever required.

## Layered design

The implementation follows [ADR 0001](0001-framework-free-business-layer.md) and `ArchitectureTest` (ArchUnit): the `business` layer depends only on the JDK and imports no Spring or JPA types.

### Database (`V12__create_refresh_token.sql`)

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

Each row represents one issued refresh token. `token_hash` holds the 64-character SHA-256 hex digest of the raw token, `family_id` groups every rotated token descended from the same login, and `revoked_at` stays empty until the token is rotated or logged out. A token is usable only when `revoked_at` is null and `expires_at` is still in the future.

### `business` layer (`vn.edu.uet.cinema.business.account`)

The domain model separates persisted state from the secret handed to clients. `RefreshToken` stores the token metadata (its ID, owning account ID, session family ID, SHA-256 hash, creation time, expiry time, and revocation time) along with helpers to check whether it is revoked or expired. `IssuedRefreshToken` bundles the raw opaque token with that saved record so the API layer sees the raw secret only at issuance time.

`RefreshTokenRepository` defines the persistence contract needed by the service: saving a new token, looking up a token by its SHA-256 hash, atomically revoking a token only if it has not been revoked yet (`revokeIfActive`, preventing concurrent refresh races), revoking an entire session family, revoking every active token for an account, and deleting tokens that expired before a given cutoff.

`RefreshTokenService` contains the JDK-only session rules. It generates 32 random bytes with `SecureRandom`, encodes them in unpadded URL-safe Base64, and hashes them with SHA-256. Logging in starts a fresh session family. Rotating a token (`rotate`) follows five steps:

1. Hash the submitted token and look it up. If no row matches, throw `InvalidRefreshTokenException`, mapped to `401 Unauthorized` in Problem Details format.
2. If the token was already revoked, revoke the whole session family (reuse detection) and throw `InvalidRefreshTokenException`.
3. If the token has expired, throw `InvalidRefreshTokenException`.
4. Attempt the atomic conditional revoke (`revokeIfActive`). If no row changed because a parallel request consumed the same token first, revoke the whole session family and throw `InvalidRefreshTokenException`.
5. Load the owning account, save a replacement token in the same session family, and return both the account and the new token pair.

Single-session logout (`revoke`) marks the matching token as revoked if it exists and is still active, returning silently otherwise so callers cannot probe whether a token was valid. All-session logout (`revokeAll`) revokes every active token belonging to the account.

### `persistence` layer (`vn.edu.uet.cinema.persistence.account`)

`RefreshTokenEntity` maps the `refresh_token` table to JPA. `SpringDataRefreshTokenRepository` extends `JpaRepository` with update and delete queries for conditional single-token revocation, whole-family revocation, whole-account revocation, and expired-row cleanup. `JpaRefreshTokenRepository` adapts those queries to the business layer's `RefreshTokenRepository` interface.

### `api` layer (`vn.edu.uet.cinema.api.account`)

`TokenIssuer` reads the access-token lifetime from configuration (`app.jwt.access-ttl`, defaulting to 15 minutes). `AccountController` exposes four token endpoints:

| Endpoint | Access | Request body | Response | Behavior |
|---|---|---|---|---|
| `POST /api/auth/login` | Public | Email and password | `200 OK` with access token, refresh token, `"Bearer"` type, and 900-second expiry | Authenticates the user and starts a new login session family. |
| `POST /api/auth/refresh` | Public | Refresh token | `200 OK` with a new access token, rotated refresh token, `"Bearer"` type, and 900-second expiry | Exchanges a valid refresh token for a new pair; invalid, expired, or reused tokens return `401`. |
| `POST /api/auth/logout` | Public | Refresh token | `204 No Content` | Revokes the supplied session; calling it again with the same token still succeeds. |
| `POST /api/auth/logout-all` | Authenticated (Bearer) | Empty | `204 No Content` | Revokes every active refresh token for the signed-in account. |

### `config` layer (`vn.edu.uet.cinema.config`)

`SecurityConfig` places `/api/auth/logout-all` behind authentication instead of leaving it inside the public `/api/auth/**` matcher, while registration, login, single-session refresh, and single-session logout stay public. `BusinessConfig` wires `RefreshTokenService` with its repository adapters and the configurable refresh-token lifetime (`app.jwt.refresh-ttl`, defaulting to 7 days).

## Core flows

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
    SVC->>DB: INSERT refresh_token_2 (same family_id)
    API-->>C: 200 { accessToken_2 (15m), refreshToken_2 }

    Note over C,DB: 3. Reuse Detection (if refreshToken_1 is replayed)
    C->>API: POST /api/auth/refresh (refreshToken_1)
    API->>SVC: rotate(refreshToken_1, now)
    SVC->>DB: SELECT -> sees revoked_at != NULL
    SVC->>DB: UPDATE revoked_at = now WHERE family_id = ?
    API-->>C: 401 Problem Details

    Note over C,DB: 4. Logout
    C->>API: POST /api/auth/logout (refreshToken_2)
    API->>SVC: revoke(refreshToken_2, now)
    SVC->>DB: UPDATE revoked_at = now WHERE token_hash = ?
    API-->>C: 204 No Content
```

## Testing

Unit tests in `RefreshTokenServiceTest` run without Spring and verify that saved hashes never match raw tokens, TTLs match configuration, rotation revokes the old token while keeping the session family ID, replaying a revoked token invalidates the entire family, expired or unknown tokens raise `InvalidRefreshTokenException`, and repeating logout succeeds.

Integration tests in `AccountControllerIT` against Testcontainers PostgreSQL cover the full register-login-refresh-profile-logout lifecycle, require a Bearer token on `/api/auth/logout-all`, and race two parallel refresh calls with the same token to verify that at most one wins while the losing race revokes the family and returns `401`.

Finally, `ArchitectureTest` confirms layer boundaries remain intact, `docs/openapi.json` is updated for the new endpoints, and `./mvnw verify` runs contract checks alongside the suite.

## Trade-offs

- Previously issued access tokens stay usable for up to 15 minutes after logout until natural expiry. This keeps normal reads and bookings stateless.
- The `refresh_token` table grows over time; a scheduled cleanup job can delete old expired rows via the repository cleanup method.
- The existing login response field names (`accessToken`, `tokenType`, `expiresIn`) remain unchanged so k6 scripts in `loadtest/` keep working, with `refreshToken` added alongside them.
