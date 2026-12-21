package vn.edu.uet.cinema.business.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages revocable refresh tokens with rotation and family-based reuse detection.
 */
public class RefreshTokenService {

	private static final int TOKEN_BYTES = 32;
	private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
	private static final HexFormat HEX = HexFormat.of();

	private final RefreshTokenRepository tokens;
	private final AccountRepository accounts;
	private final Duration ttl;
	private final SecureRandom random;

	public RefreshTokenService(RefreshTokenRepository tokens, AccountRepository accounts, Duration ttl) {
		this(tokens, accounts, ttl, new SecureRandom());
	}

	RefreshTokenService(RefreshTokenRepository tokens, AccountRepository accounts, Duration ttl, SecureRandom random) {
		this.tokens = Objects.requireNonNull(tokens, "tokens");
		this.accounts = Objects.requireNonNull(accounts, "accounts");
		if (ttl == null || ttl.isZero() || ttl.isNegative()) {
			throw new IllegalArgumentException("Refresh token TTL must be positive");
		}
		this.ttl = ttl;
		this.random = Objects.requireNonNull(random, "random");
	}

	/** Starts a new refresh token family for a fresh login. */
	public IssuedRefreshToken issue(UUID accountId, Instant now) {
		return createInFamily(accountId, UUID.randomUUID(), now);
	}

	/**
	 * Validates and rotates a refresh token. Reusing an already-revoked token (or losing a concurrent
	 * rotation race) revokes the entire token family to mitigate token theft.
	 */
	public RotatedSession rotate(String rawToken, Instant now) {
		if (rawToken == null || rawToken.isBlank()) {
			throw new InvalidRefreshTokenException();
		}
		RefreshToken existing = tokens.findByTokenHash(sha256Hex(rawToken))
			.orElseThrow(InvalidRefreshTokenException::new);
		if (existing.isRevoked()) {
			tokens.revokeFamily(existing.familyId(), now);
			throw new InvalidRefreshTokenException();
		}
		if (existing.isExpiredAt(now)) {
			throw new InvalidRefreshTokenException();
		}
		if (!tokens.revokeIfActive(existing.id(), now)) {
			tokens.revokeFamily(existing.familyId(), now);
			throw new InvalidRefreshTokenException();
		}
		Account account = accounts.findById(existing.accountId())
			.orElseThrow(InvalidRefreshTokenException::new);
		IssuedRefreshToken replacement = createInFamily(account.id(), existing.familyId(), now);
		return new RotatedSession(account, replacement);
	}

	/** Idempotent single-session logout: revokes the token if present and still active. */
	public void revoke(String rawToken, Instant now) {
		if (rawToken == null || rawToken.isBlank()) {
			return;
		}
		Optional<RefreshToken> existing = tokens.findByTokenHash(sha256Hex(rawToken));
		existing.ifPresent(token -> tokens.revokeIfActive(token.id(), now));
	}

	/** Revokes all active refresh tokens belonging to the account. */
	public void revokeAll(UUID accountId, Instant now) {
		tokens.revokeAllByAccount(accountId, now);
	}

	/** Deletes refresh tokens that expired before {@code cutoff}. */
	public int purgeExpired(Instant cutoff) {
		return tokens.deleteExpiredBefore(cutoff);
	}

	public Duration ttl() {
		return ttl;
	}

	private IssuedRefreshToken createInFamily(UUID accountId, UUID familyId, Instant now) {
		String raw = generateRawToken();
		RefreshToken saved = tokens.save(new RefreshToken(
			UUID.randomUUID(),
			accountId,
			familyId,
			sha256Hex(raw),
			now,
			now.plus(ttl),
			null));
		return new IssuedRefreshToken(raw, saved);
	}

	private String generateRawToken() {
		byte[] bytes = new byte[TOKEN_BYTES];
		random.nextBytes(bytes);
		return BASE64_URL.encodeToString(bytes);
	}

	static String sha256Hex(String value) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HEX.formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 not available", e);
		}
	}
}
