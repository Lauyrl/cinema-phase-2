package vn.edu.uet.cinema.business.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import vn.edu.uet.cinema.business.ConflictException;

class AccountServiceTest {

	private final InMemoryAccounts accounts = new InMemoryAccounts();
	private final AccountService service = new AccountService(accounts, new PrefixHasher());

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
	void ensureAdminCreatesTheAdminOnceAndRotatesItsPassword() {
		service.ensureAdmin("Admin@Cinema.local", "admin-pass");
		service.ensureAdmin("admin@cinema.local", "rotated-pass");

		assertThat(accounts.size()).isEqualTo(1);
		Account admin = service.authenticate("admin@cinema.local", "rotated-pass");
		assertThat(admin.role()).isEqualTo(Role.ADMIN);
		assertThat(admin.emailVerified()).isTrue();
		assertThatThrownBy(() -> service.authenticate("admin@cinema.local", "admin-pass"))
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
