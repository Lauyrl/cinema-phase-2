package vn.edu.uet.cinema.business.account;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import vn.edu.uet.cinema.business.NotFoundException;
import vn.edu.uet.cinema.business.PageResult;

public class AccountService {

private final AccountRepository accounts;
private final PasswordHasher passwordHasher;
private final VerificationEmailSender verificationEmailSender;
/** Checked against when the email is unknown, so both failure paths cost one hash comparison. */
private final String dummyHash;
private final EmailVerificationTokenGenerator emailVerificationTokenGenerator = new EmailVerificationTokenGenerator();

public AccountService(AccountRepository accounts, PasswordHasher passwordHasher) {
this(accounts, passwordHasher, VerificationEmailSender.NOOP);
}

public AccountService(AccountRepository accounts, PasswordHasher passwordHasher,
VerificationEmailSender verificationEmailSender) {
this.accounts = accounts;
this.passwordHasher = passwordHasher;
this.verificationEmailSender = verificationEmailSender == null
? VerificationEmailSender.NOOP
: verificationEmailSender;
this.dummyHash = passwordHasher.hash("not-a-real-password");
}

/** Self-registration always creates a Customer; Admins are seeded or created by an existing Admin. */
public Account registerCustomer(String email, String password, String fullName) {
String normalizedEmail = normalize(email);
if (accounts.existsByEmail(normalizedEmail)) {
throw new EmailTakenException();
}

String token = emailVerificationTokenGenerator.generate();
String tokenHash = emailVerificationTokenGenerator.hash(token);
Instant expiresAt = emailVerificationTokenGenerator.expirationTime();

Account saved = accounts.save(new Account(
UUID.randomUUID(), normalizedEmail, passwordHasher.hash(password), fullName.strip(), Role.CUSTOMER,
false, tokenHash, expiresAt
));
verificationEmailSender.sendVerificationEmail(saved.email(), token, expiresAt);
return saved;
}

/** Issues a new verification token for an unverified account; silently ignores unknown or verified emails. */
public void resendVerification(String email) {
String normalizedEmail = normalize(email);
Optional<Account> found = accounts.findByEmail(normalizedEmail);
if (found.isEmpty() || found.get().emailVerified()) {
return;
}

Account account = found.get();
String token = emailVerificationTokenGenerator.generate();
String tokenHash = emailVerificationTokenGenerator.hash(token);
Instant expiresAt = emailVerificationTokenGenerator.expirationTime();

Account saved = accounts.save(new Account(
account.id(), account.email(), account.passwordHash(), account.fullName(), account.role(),
false, tokenHash, expiresAt
));
verificationEmailSender.sendVerificationEmail(saved.email(), token, expiresAt);
}

/**
 * Seeds the initial Admin from environment configuration only when no Admin exists yet,
 * so runtime password changes and additional Admins persist across restarts.
 */
public void ensureAdmin(String email, String password) {
if (accounts.existsByRole(Role.ADMIN)) {
return;
}
String normalizedEmail = normalize(email);
Optional<Account> existing = accounts.findByEmail(normalizedEmail);
if (existing.isPresent()) {
Account account = existing.get();
if (account.role() != Role.ADMIN) {
throw new IllegalStateException("Configured admin email belongs to a " + account.role() + " account");
}
return;
}
try {
accounts.save(new Account(
UUID.randomUUID(), normalizedEmail, passwordHasher.hash(password), "Administrator", Role.ADMIN, true, null, null
));
} catch (EmailTakenException alreadyCreatedByAnotherInstance) {
// Several instances starting together: whoever inserts first wins, that's fine.
}
}

public Account createAdmin(String email, String password, String fullName) {
String normalizedEmail = normalize(email);
if (accounts.existsByEmail(normalizedEmail)) {
throw new EmailTakenException();
}
return accounts.save(new Account(
UUID.randomUUID(), normalizedEmail, passwordHasher.hash(password), fullName.strip(), Role.ADMIN, true, null, null
));
}

public PageResult<Account> listAdmins(int page, int size) {
return accounts.findByRole(Role.ADMIN, PageResult.normalizePage(page), PageResult.normalizeSize(size));
}

public Account changePassword(UUID accountId, String currentPassword, String newPassword) {
Account account = get(accountId);
if (!passwordHasher.matches(currentPassword, account.passwordHash())) {
throw new InvalidCredentialsException();
}
return accounts.save(new Account(
account.id(), account.email(), passwordHasher.hash(newPassword), account.fullName(), account.role(),
account.emailVerified(), account.verificationTokenHash(), account.verificationTokenExpiresAt()
));
}

public Account authenticate(String email, String password) {
Optional<Account> account = accounts.findByEmail(normalize(email));
// Always hash-compare so an unknown email takes as long as a wrong password (no account enumeration by timing).
boolean passwordMatches = passwordHasher.matches(password,
account.map(Account::passwordHash).orElse(dummyHash));
if (account.isEmpty() || !passwordMatches) {
throw new InvalidCredentialsException();
}
return account.get();
}

public Account get(UUID id) {
return accounts.findById(id).orElseThrow(() -> new NotFoundException("Account not found"));
}

private static String normalize(String email) {
return email.strip().toLowerCase(Locale.ROOT);
}

public void verifyEmail(String token) {
if (token == null || token.isBlank()) {
throw new InvalidVerificationTokenException();
}

String tokenHash = emailVerificationTokenGenerator.hash(token);

Account account = accounts
.findByVerificationTokenHash(tokenHash)
.orElseThrow(() -> new InvalidVerificationTokenException());

if (account.verificationTokenExpiresAt() == null || account.verificationTokenExpiresAt().isBefore(Instant.now())) {
throw new InvalidVerificationTokenException();
}

// important: emailVerified is now set as true
accounts.save(new Account(
account.id(), account.email(), account.passwordHash(), account.fullName(), account.role(),
true, null, null
));
}
}