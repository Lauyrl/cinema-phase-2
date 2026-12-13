package vn.edu.uet.cinema.business.account;

import java.time.Instant;
import java.util.UUID;

public record Account(
    UUID id,
    String email,
    String passwordHash,
    String fullName,
    Role role,
    boolean emailVerified,
    String verificationTokenHash,
    Instant verificationTokenExpiresAt
) {}
