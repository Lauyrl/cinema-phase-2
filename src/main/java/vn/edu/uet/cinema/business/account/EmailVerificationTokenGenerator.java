package vn.edu.uet.cinema.business.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

public class EmailVerificationTokenGenerator {
    private static final SecureRandom RANDOM = new SecureRandom();

    public String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes); // fill 'bytes' with random bytes
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            // getUrlEncoder(): uses a Base64 encoding that only outputs symbols safe for URLs, doesnt remove padding
            // withoutPadding(): Base64 converts every 3 bytes into 4 characters, if the last batch has < 3 bytes then it adds trailing '=''
    }

    public String hash(String token) {
        try {
            // Get an instance of the SHA-256 hashing algorithm
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            // Convert the token into UTF-8 bytes (getBytes()), then calculate its SHA-256 hash (digest())
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));

            // Convert the resulting hash bytes into a hexadecimal string
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    public Instant expirationTime() {
        return Instant.now().plus(Duration.ofMinutes(15));
    }
}
