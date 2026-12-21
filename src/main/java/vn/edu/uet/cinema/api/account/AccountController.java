package vn.edu.uet.cinema.api.account;

import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.AccountService;
import vn.edu.uet.cinema.business.account.IssuedRefreshToken;
import vn.edu.uet.cinema.business.account.RefreshTokenService;
import vn.edu.uet.cinema.business.account.Role;
import vn.edu.uet.cinema.business.account.RotatedSession;
import vn.edu.uet.cinema.business.audit.AuditAction;
import vn.edu.uet.cinema.business.audit.AuditLogService;
import vn.edu.uet.cinema.business.audit.AuditTargetType;
import vn.edu.uet.cinema.config.OpenApiConfig;

@RestController
@Tag(name = "Accounts", description = "Customer registration, login, and the authenticated account.")
class AccountController {

private final AccountService accounts;
private final RefreshTokenService refreshTokens;
private final TokenIssuer tokens;
private final AuditLogService auditLogs;

AccountController(AccountService accounts, RefreshTokenService refreshTokens, TokenIssuer tokens,
AuditLogService auditLogs) {
this.accounts = accounts;
this.refreshTokens = refreshTokens;
this.tokens = tokens;
this.auditLogs = auditLogs;
}

@PostMapping("/api/auth/register")
@Operation(summary = "Register a customer account", description = "Public self-registration creates a CUSTOMER account. "
+ "Email addresses are normalized; an existing email returns 409. The password must contain at least 8 characters.")
@ResponseStatus(HttpStatus.CREATED)
@ApiResponse(responseCode = "400", description = "The request contains invalid fields.",
content = @Content(mediaType = "application/problem+json",
schema = @Schema(ref = "#/components/schemas/ValidationProblem"),
examples = @ExampleObject(name = "Invalid registration fields", value = "{\"type\":\"about:blank\","
+ "\"title\":\"Bad Request\",\"status\":400,\"detail\":\"Request validation failed.\","
+ "\"errors\":[{\"field\":\"password\","
+ "\"message\":\"Password must be at least 8 characters\"}]}")))
AccountResponse register(@Valid @RequestBody RegisterRequest request) {
return AccountResponse.from(accounts.registerCustomer(request.email(), request.password(), request.fullName()));
}

@PostMapping("/api/auth/login")
@Operation(summary = "Log in", description = "Public login authenticates with email and password and returns a short-lived "
+ "Bearer access token together with a revocable refresh token. Unknown email and wrong password share the same 401 "
+ "response; login applies only nonblank validation.")
TokenResponse login(@Valid @RequestBody LoginRequest request) {
Account account = accounts.authenticate(request.email(), request.password());
IssuedRefreshToken refresh = refreshTokens.issue(account.id(), Instant.now());
return new TokenResponse(tokens.issue(account), refresh.rawToken(), "Bearer", tokens.ttl().toSeconds());
}

@PostMapping("/api/auth/refresh")
@Operation(summary = "Refresh access token", description = "Exchanges a valid refresh token for a new access token and a "
+ "rotated refresh token. Reusing a revoked refresh token revokes the entire token family and returns 401.")
TokenResponse refresh(@Valid @RequestBody RefreshRequest request) {
RotatedSession session = refreshTokens.rotate(request.refreshToken(), Instant.now());
return new TokenResponse(tokens.issue(session.account()), session.refreshToken().rawToken(), "Bearer",
tokens.ttl().toSeconds());
}

@PostMapping("/api/auth/logout")
@ResponseStatus(HttpStatus.NO_CONTENT)
@Operation(summary = "Log out current session", description = "Revokes the supplied refresh token. Idempotent: revoking "
+ "an unknown or already-revoked token still returns 204.")
void logout(@Valid @RequestBody RefreshRequest request) {
refreshTokens.revoke(request.refreshToken(), Instant.now());
}

@PostMapping("/api/auth/logout-all")
@ResponseStatus(HttpStatus.NO_CONTENT)
@Operation(summary = "Log out all sessions", description = "Revokes every active refresh token belonging to the "
+ "authenticated account.")
@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
void logoutAll(@AuthenticationPrincipal Jwt jwt) {
refreshTokens.revokeAll(UUID.fromString(jwt.getSubject()), Instant.now());
}

@GetMapping("/api/me")
@Operation(summary = "Get the authenticated account", description = "Returns the account identified by the JWT subject. "
+ "Any authenticated role may call this operation; if the account no longer exists the response is 404.")
@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
AccountResponse me(@AuthenticationPrincipal Jwt jwt) {
return AccountResponse.from(accounts.get(UUID.fromString(jwt.getSubject())));
}

@PostMapping("/api/me/password")
@ResponseStatus(HttpStatus.NO_CONTENT)
@Operation(summary = "Change password", description = "Updates the authenticated account's password without restarting "
+ "the server and revokes all active refresh tokens. Returns 401 if the current password is incorrect.")
@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
void changePassword(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChangePasswordRequest request) {
UUID accountId = UUID.fromString(jwt.getSubject());
Account updated = accounts.changePassword(accountId, request.currentPassword(), request.newPassword());
refreshTokens.revokeAll(accountId, Instant.now());
if (updated.role() == Role.ADMIN) {
auditLogs.record(accountId, AuditAction.CHANGE_PASSWORD, AuditTargetType.ACCOUNT, accountId,
"Changed password for admin account: " + updated.email());
}
}

@GetMapping("/api/auth/verify")
@Operation(summary = "Verify an email with an email verification token",
description = "Validates the verification token and marks the matching account's email as verified. "
+ "Returns 400 if the token is missing, unknown, or expired.")
@ResponseStatus(HttpStatus.NO_CONTENT)
ResponseEntity<Void> verify(@RequestParam String token) {
accounts.verifyEmail(token);
return ResponseEntity.noContent().build();
}

@PostMapping("/api/auth/resend-verification")
@Operation(summary = "Resend email verification", description = "Issues a fresh verification token for an unverified "
+ "account. Always returns 204 for valid emails regardless of whether the account exists or is already verified.")
@ResponseStatus(HttpStatus.NO_CONTENT)
void resendVerification(@Valid @RequestBody ResendVerificationRequest request) {
accounts.resendVerification(request.email());
}

// BCrypt only reads the first 72 bytes of a password.
@Schema(name = "RegisterRequest")
record RegisterRequest(@NotBlank(message = "Email is required") @Email(message = "Email must be valid")
@Size(max = 255, message = "Email is not allowed")
@Schema(description = "Nonblank email address used to identify the account.", minLength = 1,
example = "alice@example.com") String email,
@NotBlank(message = "Password is required")
@Size(min = 8, message = "Password must be at least 8 characters") @RegistrationPasswordLimit
@Schema(description = "Password with a minimum length of 8 characters.", minLength = 8,
example = "correctHorseBatteryStaple") String password,
@NotBlank(message = "Full name is required") @Size(max = 255, message = "Full name is not allowed")
@Schema(description = "Customer's nonblank full name.", minLength = 1, example = "Alice Nguyen") String fullName) {
}

@Schema(name = "ResendVerificationRequest")
record ResendVerificationRequest(@NotBlank(message = "Email is required") @Email(message = "Email must be valid")
@Size(max = 255, message = "Email is not allowed")
@Schema(description = "Registered email address awaiting verification.", minLength = 1,
example = "alice@example.com") String email) {
}

@Schema(name = "ChangePasswordRequest")
record ChangePasswordRequest(
@NotBlank(message = "Current password is required")
@Schema(description = "Account's current password.", minLength = 1, example = "oldPassword123")
String currentPassword,
@NotBlank(message = "New password is required")
@Size(min = 8, message = "Password must be at least 8 characters") @RegistrationPasswordLimit
@Schema(description = "New password with a minimum length of 8 characters.", minLength = 8,
example = "newStrongPassword456")
String newPassword) {
}

record LoginRequest(@NotBlank @Schema(description = "Registered email address.", minLength = 1,
example = "alice@example.com") String email,
@NotBlank @Schema(description = "Account password.", minLength = 1,
example = "correctHorseBatteryStaple") String password) {
}

record RefreshRequest(@NotBlank(message = "Refresh token is required")
@Schema(description = "Opaque refresh token previously issued by login or refresh.", minLength = 1)
String refreshToken) {
}

record TokenResponse(@Schema(description = "Signed HS256 short-lived access token.") String accessToken,
@Schema(description = "Revocable opaque refresh token.") String refreshToken,
@Schema(description = "Authorization scheme.", example = "Bearer") String tokenType,
@Schema(description = "Access token lifetime in seconds.", example = "900") long expiresIn) {
}

record AccountResponse(@Schema(description = "Account identifier.", example = "550e8400-e29b-41d4-a716-446655440000")
UUID id,
@Schema(description = "Normalized email address.", example = "alice@example.com") String email,
@Schema(description = "Account holder's full name.", example = "Alice Nguyen") String fullName,
@Schema(description = "Account role.", example = "CUSTOMER") String role) {

static AccountResponse from(Account account) {
return new AccountResponse(account.id(), account.email(), account.fullName(), account.role().name());
}
}
}