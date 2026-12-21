package vn.edu.uet.cinema.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.housekeeping")
public class HousekeepingProperties {

	private boolean enabled = true;
	private Duration fixedDelay = Duration.ofMinutes(5);
	private Duration refreshTokenRetention = Duration.ofDays(1);
	private Duration lapsedHoldGrace = Duration.ofMinutes(5);

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public Duration getFixedDelay() {
		return fixedDelay;
	}

	public void setFixedDelay(Duration fixedDelay) {
		this.fixedDelay = fixedDelay;
	}

	public Duration getRefreshTokenRetention() {
		return refreshTokenRetention;
	}

	public void setRefreshTokenRetention(Duration refreshTokenRetention) {
		this.refreshTokenRetention = refreshTokenRetention;
	}

	public Duration getLapsedHoldGrace() {
		return lapsedHoldGrace;
	}

	public void setLapsedHoldGrace(Duration lapsedHoldGrace) {
		this.lapsedHoldGrace = lapsedHoldGrace;
	}
}
