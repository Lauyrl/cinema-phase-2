package vn.edu.uet.cinema.business.account;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface RefreshTokenRepository {

	RefreshToken save(RefreshToken token);

	Optional<RefreshToken> findByTokenHash(String tokenHash);

	/** Atomically marks the token revoked only if it is currently active; returns true if updated. */
	boolean revokeIfActive(UUID id, Instant revokedAt);

	void revokeFamily(UUID familyId, Instant revokedAt);

	void revokeAllByAccount(UUID accountId, Instant revokedAt);

	int deleteExpiredBefore(Instant cutoff);
}
