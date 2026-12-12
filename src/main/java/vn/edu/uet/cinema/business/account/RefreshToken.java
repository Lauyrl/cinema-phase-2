package vn.edu.uet.cinema.business.account;

import java.time.Instant;
import java.util.UUID;

public record RefreshToken(
	UUID id,
	UUID accountId,
	UUID familyId,
	String tokenHash,
	Instant createdAt,
	Instant expiresAt,
	Instant revokedAt
) {

	public boolean isRevoked() {
		return revokedAt != null;
	}

	public boolean isExpiredAt(Instant now) {
		return !now.isBefore(expiresAt);
	}
}
