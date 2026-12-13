package vn.edu.uet.cinema.business.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RefreshTokenServiceTest {

	private static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
	private static final Duration TTL = Duration.ofDays(7);

	private InMemoryRefreshTokens tokens;
	private InMemoryAccounts accounts;
	private RefreshTokenService service;
	private Account alice;

	@BeforeEach
	void setUp() {
		tokens = new InMemoryRefreshTokens();
		accounts = new InMemoryAccounts();
		service = new RefreshTokenService(tokens, accounts, TTL);
		alice = accounts.save(new Account(UUID.randomUUID(), "alice@example.com", "hash", "Alice", Role.CUSTOMER,
			true, null, null));
	}

	@Test
	void issueStoresOnlySha256HashAndSetsExpiry() {
		IssuedRefreshToken issued = service.issue(alice.id(), T0);

		assertThat(issued.rawToken()).isNotBlank();
		assertThat(issued.token().tokenHash()).hasSize(64).isNotEqualTo(issued.rawToken());
		assertThat(issued.token().expiresAt()).isEqualTo(T0.plus(TTL));
		assertThat(issued.token().isRevoked()).isFalse();
	}

	@Test
	void rotateRevokesOldTokenAndIssuesReplacementInSameFamily() {
		IssuedRefreshToken first = service.issue(alice.id(), T0);
		Instant t1 = T0.plusSeconds(60);

		RotatedSession rotated = service.rotate(first.rawToken(), t1);

		assertThat(rotated.account().id()).isEqualTo(alice.id());
		assertThat(rotated.refreshToken().rawToken()).isNotEqualTo(first.rawToken());
		assertThat(rotated.refreshToken().token().familyId()).isEqualTo(first.token().familyId());
		assertThat(tokens.findByTokenHash(first.token().tokenHash()).orElseThrow().isRevoked()).isTrue();
	}

	@Test
	void reusingRevokedTokenRevokesEntireFamily() {
		IssuedRefreshToken first = service.issue(alice.id(), T0);
		RotatedSession second = service.rotate(first.rawToken(), T0.plusSeconds(60));

		// Reusing the already-rotated first token signals theft -> revokes second token too
		assertThatThrownBy(() -> service.rotate(first.rawToken(), T0.plusSeconds(120)))
			.isInstanceOf(InvalidRefreshTokenException.class);

		assertThatThrownBy(() -> service.rotate(second.refreshToken().rawToken(), T0.plusSeconds(180)))
			.isInstanceOf(InvalidRefreshTokenException.class);
	}

	@Test
	void expiredOrUnknownTokenIsRejected() {
		IssuedRefreshToken issued = service.issue(alice.id(), T0);

		assertThatThrownBy(() -> service.rotate(issued.rawToken(), T0.plus(TTL)))
			.isInstanceOf(InvalidRefreshTokenException.class);
		assertThatThrownBy(() -> service.rotate("does-not-exist", T0.plusSeconds(10)))
			.isInstanceOf(InvalidRefreshTokenException.class);
		assertThatThrownBy(() -> service.rotate("   ", T0.plusSeconds(10)))
			.isInstanceOf(InvalidRefreshTokenException.class);
	}

	@Test
	void revokeIsIdempotentAndRevokeAllInvalidatesAllSessions() {
		IssuedRefreshToken s1 = service.issue(alice.id(), T0);
		IssuedRefreshToken s2 = service.issue(alice.id(), T0);

		service.revoke(s1.rawToken(), T0.plusSeconds(10));
		service.revoke(s1.rawToken(), T0.plusSeconds(20)); // idempotent
		service.revoke("unknown-token", T0.plusSeconds(30)); // idempotent

		assertThatThrownBy(() -> service.rotate(s1.rawToken(), T0.plusSeconds(40)))
			.isInstanceOf(InvalidRefreshTokenException.class);
		// s2 is in another family, still active until revokeAll
		RotatedSession s2Rotated = service.rotate(s2.rawToken(), T0.plusSeconds(50));

		service.revokeAll(alice.id(), T0.plusSeconds(60));
		assertThatThrownBy(() -> service.rotate(s2Rotated.refreshToken().rawToken(), T0.plusSeconds(70)))
			.isInstanceOf(InvalidRefreshTokenException.class);
	}
}
