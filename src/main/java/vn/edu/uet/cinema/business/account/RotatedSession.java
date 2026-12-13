package vn.edu.uet.cinema.business.account;

/** Result of rotating a refresh token: the owning account and the replacement refresh token. */
public record RotatedSession(Account account, IssuedRefreshToken refreshToken) {
}
