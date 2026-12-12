package vn.edu.uet.cinema.business.account;

/**
 * A newly minted refresh token pair: the raw opaque token (returned once to the client)
 * and its persisted metadata (which stores only the SHA-256 hash).
 */
public record IssuedRefreshToken(String rawToken, RefreshToken token) {
}
