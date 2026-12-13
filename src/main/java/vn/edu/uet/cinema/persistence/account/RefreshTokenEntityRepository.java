package vn.edu.uet.cinema.persistence.account;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface RefreshTokenEntityRepository extends JpaRepository<RefreshTokenEntity, UUID> {

	Optional<RefreshTokenEntity> findByTokenHash(String tokenHash);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("UPDATE RefreshTokenEntity t SET t.revokedAt = :revokedAt WHERE t.id = :id AND t.revokedAt IS NULL")
	int revokeIfActive(@Param("id") UUID id, @Param("revokedAt") Instant revokedAt);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("UPDATE RefreshTokenEntity t SET t.revokedAt = :revokedAt WHERE t.familyId = :familyId AND t.revokedAt IS NULL")
	int revokeFamily(@Param("familyId") UUID familyId, @Param("revokedAt") Instant revokedAt);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("UPDATE RefreshTokenEntity t SET t.revokedAt = :revokedAt WHERE t.accountId = :accountId AND t.revokedAt IS NULL")
	int revokeAllByAccount(@Param("accountId") UUID accountId, @Param("revokedAt") Instant revokedAt);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("DELETE FROM RefreshTokenEntity t WHERE t.expiresAt < :cutoff")
	int deleteExpiredBefore(@Param("cutoff") Instant cutoff);
}
