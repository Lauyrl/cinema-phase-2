package vn.edu.uet.cinema.api.account;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.uet.cinema.api.PageResponse;
import vn.edu.uet.cinema.api.account.AccountController.AccountResponse;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.AccountService;
import vn.edu.uet.cinema.business.audit.AuditAction;
import vn.edu.uet.cinema.business.audit.AuditLogService;
import vn.edu.uet.cinema.business.audit.AuditTargetType;
import vn.edu.uet.cinema.config.OpenApiConfig;

@RestController
@Tag(name = "Admin Management", description = "Create and list administrator accounts.")
class AdminAccountController {

private final AccountService accounts;
private final AuditLogService auditLogs;

AdminAccountController(AccountService accounts, AuditLogService auditLogs) {
this.accounts = accounts;
this.auditLogs = auditLogs;
}

@GetMapping("/api/admin/admins")
@Operation(summary = "List admin accounts", description = "Returns a paginated list of ADMIN accounts. Requires ADMIN.")
@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
PageResponse<AccountResponse> list(
@Parameter(description = "1-based page number (defaults to 1).", example = "1")
@RequestParam(defaultValue = "1") int page,
@Parameter(description = "Page size (defaults to 20, max 100).", example = "20")
@RequestParam(defaultValue = "20") int size) {
return PageResponse.from(accounts.listAdmins(page, size).map(AccountResponse::from));
}

@PostMapping("/api/admin/admins")
@ResponseStatus(HttpStatus.CREATED)
@Operation(summary = "Create an admin account", description = "Creates a new ADMIN account with a verified email. "
+ "Existing email returns 409. Requires ADMIN.")
@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
AccountResponse create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateAdminRequest request) {
Account created = accounts.createAdmin(request.email(), request.password(), request.fullName());
auditLogs.record(UUID.fromString(jwt.getSubject()), AuditAction.CREATE_ADMIN, AuditTargetType.ACCOUNT,
created.id(), "Created admin account: " + created.email());
return AccountResponse.from(created);
}

@Schema(name = "CreateAdminRequest")
record CreateAdminRequest(
@NotBlank(message = "Email is required") @Email(message = "Email must be valid")
@Size(max = 255, message = "Email is not allowed")
@Schema(description = "Nonblank email address for the new admin.", minLength = 1,
example = "admin2@cinema.local") String email,
@NotBlank(message = "Password is required")
@Size(min = 8, message = "Password must be at least 8 characters") @RegistrationPasswordLimit
@Schema(description = "Password with a minimum length of 8 characters.", minLength = 8,
example = "correctHorseBatteryStaple") String password,
@NotBlank(message = "Full name is required") @Size(max = 255, message = "Full name is not allowed")
@Schema(description = "Admin's nonblank full name.", minLength = 1, example = "Tran Van B") String fullName) {
}
}