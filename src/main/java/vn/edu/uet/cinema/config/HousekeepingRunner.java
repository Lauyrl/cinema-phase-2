package vn.edu.uet.cinema.config;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionOperations;
import vn.edu.uet.cinema.business.account.RefreshTokenService;
import vn.edu.uet.cinema.business.booking.BookingService;

/**
 * Multi-instance-safe cleanup runner guarded by a transaction-scoped PostgreSQL advisory lock.
 */
public class HousekeepingRunner {

	private static final Logger log = LoggerFactory.getLogger(HousekeepingRunner.class);
	private static final String ADVISORY_LOCK_KEY = "cinema:housekeeping";

	private final TransactionOperations transaction;
	private final JdbcTemplate jdbcTemplate;
	private final RefreshTokenService refreshTokens;
	private final BookingService bookings;
	private final HousekeepingProperties properties;

	public HousekeepingRunner(
			TransactionOperations transaction,
			JdbcTemplate jdbcTemplate,
			RefreshTokenService refreshTokens,
			BookingService bookings,
			HousekeepingProperties properties) {
		this.transaction = transaction;
		this.jdbcTemplate = jdbcTemplate;
		this.refreshTokens = refreshTokens;
		this.bookings = bookings;
		this.properties = properties;
	}

	public CleanupResult runCleanup() {
		return runCleanup(Instant.now());
	}

	public CleanupResult runCleanup(Instant now) {
		CleanupResult result = transaction.execute(status -> {
			Boolean acquired = jdbcTemplate.queryForObject(
				"SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))",
				Boolean.class,
				ADVISORY_LOCK_KEY);
			if (!Boolean.TRUE.equals(acquired)) {
				return new CleanupResult(0, 0, false);
			}
			int purgedTokens = refreshTokens.purgeExpired(now.minus(properties.getRefreshTokenRetention()));
			int purgedHolds = bookings.purgeLapsedHolds(now.minus(properties.getLapsedHoldGrace()));
			return new CleanupResult(purgedTokens, purgedHolds, true);
		});
		if (result == null) {
			return new CleanupResult(0, 0, false);
		}
		if (result.lockAcquired() && (result.purgedRefreshTokens() > 0 || result.purgedLapsedHolds() > 0)) {
			log.info("Housekeeping purged {} expired refresh token(s) and {} lapsed pending booking(s)",
				result.purgedRefreshTokens(), result.purgedLapsedHolds());
		}
		return result;
	}

	public record CleanupResult(int purgedRefreshTokens, int purgedLapsedHolds, boolean lockAcquired) {
	}
}
