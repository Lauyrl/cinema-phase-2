package vn.edu.uet.cinema.business.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.PageResult;

class AccountServiceTest {

private final InMemoryAccounts accounts = new InMemoryAccounts();
private final RecordingEmailSender emailSender = new RecordingEmailSender();
private final AccountService service = new AccountService(accounts, new PrefixHasher(), emailSender);

@Test
void registersCustomerWithNormalizedEmailAndHashedPassword() {
Account account = service.registerCustomer("  Alice@Example.COM ", "secret123", " Alice ");

assertThat(account.email()).isEqualTo("alice@example.com");
assertThat(account.fullName()).isEqualTo("Alice");
assertThat(account.role()).isEqualTo(Role.CUSTOMER);
assertThat(account.passwordHash()).isEqualTo("hashed:secret123");
}

@Test
void rejectsDuplicateEmailRegardlessOfCase() {
service.registerCustomer("alice@example.com", "secret123", "Alice");

assertThatThrownBy(() -> service.registerCustomer("ALICE@example.com", "other1234", "Alice 2"))
.isInstanceOf(ConflictException.class);
}

@Test
void authenticatesWithCorrectPasswordOnly() {
Account registered = service.registerCustomer("alice@example.com", "secret123", "Alice");

assertThat(service.authenticate("Alice@example.com", "secret123")).isEqualTo(registered);
assertThatThrownBy(() -> service.authenticate("alice@example.com", "wrong"))
.isInstanceOf(InvalidCredentialsException.class);
assertThatThrownBy(() -> service.authenticate("nobody@example.com", "secret123"))
.isInstanceOf(InvalidCredentialsException.class);
}

@Test
void ensureAdminSeedsOnlyWhenNoAdminExistsAndDoesNotOverwritePassword() {
service.ensureAdmin("Admin@Cinema.local", "admin-pass");
service.ensureAdmin("admin@cinema.local", "other-pass");
service.ensureAdmin("second@cinema.local", "second-pass");

assertThat(accounts.size()).isEqualTo(1);
Account admin = service.authenticate("admin@cinema.local", "admin-pass");
assertThat(admin.role()).isEqualTo(Role.ADMIN);
assertThat(admin.emailVerified()).isTrue();
assertThatThrownBy(() -> service.authenticate("admin@cinema.local", "other-pass"))
.isInstanceOf(InvalidCredentialsException.class);
}

@Test
void createAdminCreatesVerifiedAdminAndRejectsDuplicateEmail() {
Account admin = service.createAdmin("  Admin2@Cinema.local ", "strongPass1", " Tran Van B ");

assertThat(admin.email()).isEqualTo("admin2@cinema.local");
assertThat(admin.fullName()).isEqualTo("Tran Van B");
assertThat(admin.role()).isEqualTo(Role.ADMIN);
assertThat(admin.emailVerified()).isTrue();
assertThatThrownBy(() -> service.createAdmin("ADMIN2@cinema.local", "otherPass2", "Duplicate"))
.isInstanceOf(ConflictException.class);
}

@Test
void listAdminsReturnsOnlyAdminAccountsPaginated() {
service.registerCustomer("cust@example.com", "secret123", "Customer");
service.createAdmin("a1@cinema.local", "secret123", "Admin 1");
service.createAdmin("a2@cinema.local", "secret123", "Admin 2");

PageResult<Account> page = service.listAdmins(1, 1);

assertThat(page.totalItems()).isEqualTo(2);
assertThat(page.totalPages()).isEqualTo(2);
assertThat(page.items()).extracting(Account::email).containsExactly("a1@cinema.local");
}

@Test
void changePasswordUpdatesPasswordAndRejectsWrongCurrentPassword() {
Account admin = service.createAdmin("admin@cinema.local", "old-pass-1", "Admin");

assertThatThrownBy(() -> service.changePassword(admin.id(), "wrong-pass", "new-pass-2"))
.isInstanceOf(InvalidCredentialsException.class);

service.changePassword(admin.id(), "old-pass-1", "new-pass-2");

assertThat(service.authenticate("admin@cinema.local", "new-pass-2").id()).isEqualTo(admin.id());
assertThatThrownBy(() -> service.authenticate("admin@cinema.local", "old-pass-1"))
.isInstanceOf(InvalidCredentialsException.class);
}

@Test
void verifyEmailRejectsBlankUnknownAndExpiredTokens() {
assertThatThrownBy(() -> service.verifyEmail(null))
.isInstanceOf(InvalidVerificationTokenException.class);
assertThatThrownBy(() -> service.verifyEmail("   "))
.isInstanceOf(InvalidVerificationTokenException.class);
assertThatThrownBy(() -> service.verifyEmail("unknown-token"))
.isInstanceOf(InvalidVerificationTokenException.class);

EmailVerificationTokenGenerator generator = new EmailVerificationTokenGenerator();
String expiredToken = generator.generate();
accounts.save(new Account(UUID.randomUUID(), "expired@example.com", "hashed:pw", "Expired", Role.CUSTOMER,
false, generator.hash(expiredToken), Instant.now().minusSeconds(60)));
assertThatThrownBy(() -> service.verifyEmail(expiredToken))
.isInstanceOf(InvalidVerificationTokenException.class);

String validToken = generator.generate();
Account pending = accounts.save(new Account(UUID.randomUUID(), "valid@example.com", "hashed:pw", "Valid",
Role.CUSTOMER, false, generator.hash(validToken), Instant.now().plusSeconds(300)));
service.verifyEmail(validToken);

Account verified = service.get(pending.id());
assertThat(verified.emailVerified()).isTrue();
assertThat(verified.verificationTokenHash()).isNull();
assertThat(verified.verificationTokenExpiresAt()).isNull();
assertThatThrownBy(() -> service.verifyEmail(validToken))
.isInstanceOf(InvalidVerificationTokenException.class);
}

@Test
void ensureAdminRefusesToPromoteACustomer() {
service.registerCustomer("boss@example.com", "secret123", "Boss");

assertThatThrownBy(() -> service.ensureAdmin("boss@example.com", "admin-pass"))
.isInstanceOf(IllegalStateException.class);
}

@Test
void unknownEmailStillCostsAHashComparison() {
CountingHasher hasher = new CountingHasher();
AccountService counted = new AccountService(new InMemoryAccounts(), hasher);

assertThatThrownBy(() -> counted.authenticate("nobody@example.com", "secret123"))
.isInstanceOf(InvalidCredentialsException.class);
assertThat(hasher.matchCalls).isEqualTo(1);
}

@Test
void registerAndResendVerificationDispatchTokensAndIgnoreUnknownOrVerified() {
service.registerCustomer("bob@example.com", "secret123", "Bob");
assertThat(emailSender.sent).hasSize(1);
String firstToken = emailSender.sent.getFirst().token();

// Resending rotates token and invalidates the old one
service.resendVerification("  BOB@Example.com ");
assertThat(emailSender.sent).hasSize(2);
String secondToken = emailSender.sent.get(1).token();
assertThat(secondToken).isNotEqualTo(firstToken);

assertThatThrownBy(() -> service.verifyEmail(firstToken))
.isInstanceOf(InvalidVerificationTokenException.class);
service.verifyEmail(secondToken);

// Already verified and unknown emails are silent no-ops
service.resendVerification("bob@example.com");
service.resendVerification("missing@example.com");
assertThat(emailSender.sent).hasSize(2);
}

private static class RecordingEmailSender implements VerificationEmailSender {

record SentEmail(String email, String token, Instant expiresAt) {
}

final List<SentEmail> sent = new ArrayList<>();

@Override
public void sendVerificationEmail(String email, String rawToken, Instant expiresAt) {
sent.add(new SentEmail(email, rawToken, expiresAt));
}
}

private static class PrefixHasher implements PasswordHasher {

public String hash(String rawPassword) {
return "hashed:" + rawPassword;
}

public boolean matches(String rawPassword, String hash) {
return hash.equals(hash(rawPassword));
}
}

private static class CountingHasher extends PrefixHasher {

int matchCalls;

@Override
public boolean matches(String rawPassword, String hash) {
matchCalls++;
return super.matches(rawPassword, hash);
}
}
}