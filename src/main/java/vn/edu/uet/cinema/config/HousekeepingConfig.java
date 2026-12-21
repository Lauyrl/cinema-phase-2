package vn.edu.uet.cinema.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionOperations;
import vn.edu.uet.cinema.business.account.RefreshTokenService;
import vn.edu.uet.cinema.business.booking.BookingService;

@Configuration
@EnableConfigurationProperties(HousekeepingProperties.class)
public class HousekeepingConfig {

	@Bean
	HousekeepingRunner housekeepingRunner(
			TransactionOperations transaction,
			JdbcTemplate jdbcTemplate,
			RefreshTokenService refreshTokens,
			BookingService bookings,
			HousekeepingProperties properties) {
		return new HousekeepingRunner(transaction, jdbcTemplate, refreshTokens, bookings, properties);
	}

	@Configuration
	@EnableScheduling
	@ConditionalOnProperty(name = "app.housekeeping.enabled", havingValue = "true", matchIfMissing = true)
	static class HousekeepingSchedulingConfig {

		@Bean
		HousekeepingScheduler housekeepingScheduler(HousekeepingRunner runner) {
			return new HousekeepingScheduler(runner);
		}
	}

	static class HousekeepingScheduler {

		private static final Logger log = LoggerFactory.getLogger(HousekeepingScheduler.class);

		private final HousekeepingRunner runner;

		HousekeepingScheduler(HousekeepingRunner runner) {
			this.runner = runner;
		}

		@Scheduled(fixedDelayString = "${app.housekeeping.fixed-delay:PT5M}")
		public void run() {
			try {
				runner.runCleanup();
			} catch (RuntimeException e) {
				log.error("Housekeeping cleanup failed", e);
			}
		}
	}
}
