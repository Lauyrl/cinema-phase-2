package vn.edu.uet.cinema.business.account;

import java.time.Instant;

public interface VerificationEmailSender {

	VerificationEmailSender NOOP = (email, rawToken, expiresAt) -> {};

	void sendVerificationEmail(String email, String rawToken, Instant expiresAt);
}
