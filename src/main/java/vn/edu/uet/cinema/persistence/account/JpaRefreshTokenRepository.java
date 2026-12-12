package vn.edu.uet.cinema.persistence.account;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.uet.cinema.business.account.RefreshToken;
import vn.edu.uet.cinema.business.account.RefreshTokenRepository;

@Repository
class JpaRefreshTokenRepository implements RefreshTokenRepository {

	private final RefreshTokenEntityRepository jpa;

	JpaRefreshTokenRepository(RefreshTokenEntityRepository jpa) {
		this.jpa = jpa;
	}

	@Override
	@Transactional
	public RefreshToken save(RefreshToken token) {
		return jpa.saveAndFlush(RefreshTokenEntity.from(token)).toRefreshToken();
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<RefreshToken> findByTokenHash(String tokenHash) {
		return jpa.findByTokenHash(tokenHash).map(RefreshTokenEntity::toRefreshToken);
	}

	@Override
	@Transactional
	public boolean revokeIfActive(UUID id, Instant revokedAt) {
		return jpa.revokeIfActive(id, revokedAt) > 0;
	}

	@Override
	@Transactional
	public void revokeFamily(UUID familyId, Instant revokedAt) {
		jpa.revokeFamily(familyId, revokedAt);
	}

	@Override
	@Transactional
	public void revokeAllByAccount(UUID accountId, Instant revokedAt) {
		jpa.revokeAllByAccount(accountId, revokedAt);
	}

	@Override
	@Transactional
	public int deleteExpiredBefore(Instant cutoff) {
		return jpa.deleteExpiredBefore(cutoff);
	}
}
