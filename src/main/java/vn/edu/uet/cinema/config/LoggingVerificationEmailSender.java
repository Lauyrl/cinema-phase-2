package vn.edu.uet.cinema.config;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import vn.edu.uet.cinema.business.account.VerificationEmailSender;

/**
 * Structured-log implementation of {@link VerificationEmailSender}.
 * Verification tokens are redacted unless explicitly enabled for local development.
 */
class LoggingVerificationEmailSender implements VerificationEmailSender {

	private static final Logger log = LoggerFactory.getLogger(LoggingVerificationEmailSender.class);

	private final String baseUrl;
	private final boolean logVerificationToken;

	LoggingVerificationEmailSender(String baseUrl, boolean logVerificationToken) {
		this.baseUrl = baseUrl == null || baseUrl.isBlank()
			? "http://localhost:8080"
			: baseUrl.replaceAll("/+$", "");
		this.logVerificationToken = logVerificationToken;
	}

	@Override
	public void sendVerificationEmail(String email, String rawToken, Instant expiresAt) {
		if (logVerificationToken) {
			log.info("Verification email prepared for email={} expiresAt={} link={}/api/auth/verify?token={}",
				email, expiresAt, baseUrl, rawToken);
		} else {
			log.info("Verification email queued for email={} expiresAt={} (token redacted)", email, expiresAt);
		}
	}
}
