package vn.edu.uet.cinema.business.account;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

class InMemoryRefreshTokens implements RefreshTokenRepository {

	private final Map<UUID, RefreshToken> byId = new ConcurrentHashMap<>();

	@Override
	public RefreshToken save(RefreshToken token) {
		byId.put(token.id(), token);
		return token;
	}

	@Override
	public Optional<RefreshToken> findByTokenHash(String tokenHash) {
		return byId.values().stream().filter(t -> t.tokenHash().equals(tokenHash)).findFirst();
	}

	@Override
	public boolean revokeIfActive(UUID id, Instant revokedAt) {
		RefreshToken current = byId.get(id);
		if (current == null || current.isRevoked()) {
			return false;
		}
		RefreshToken updated = new RefreshToken(current.id(), current.accountId(), current.familyId(),
			current.tokenHash(), current.createdAt(), current.expiresAt(), revokedAt);
		return byId.replace(id, current, updated);
	}

	@Override
	public void revokeFamily(UUID familyId, Instant revokedAt) {
		byId.replaceAll((id, t) -> t.familyId().equals(familyId) && !t.isRevoked()
			? new RefreshToken(t.id(), t.accountId(), t.familyId(), t.tokenHash(), t.createdAt(), t.expiresAt(),
				revokedAt)
			: t);
	}

	@Override
	public void revokeAllByAccount(UUID accountId, Instant revokedAt) {
		byId.replaceAll((id, t) -> t.accountId().equals(accountId) && !t.isRevoked()
			? new RefreshToken(t.id(), t.accountId(), t.familyId(), t.tokenHash(), t.createdAt(), t.expiresAt(),
				revokedAt)
			: t);
	}

	@Override
	public int deleteExpiredBefore(Instant cutoff) {
		int before = byId.size();
		byId.values().removeIf(t -> t.expiresAt().isBefore(cutoff));
		return before - byId.size();
	}
}
