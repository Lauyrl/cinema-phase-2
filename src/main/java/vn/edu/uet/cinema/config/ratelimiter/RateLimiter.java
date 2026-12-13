package vn.edu.uet.cinema.config.ratelimiter;

import java.time.Duration;
import java.util.Objects;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import org.springframework.stereotype.Component;

/**
 * Thread-safe token-bucket rate limiter.
 *
 * Different users and rate-limit policies/configurations get have distinct buckets.
 * Caffeine bounds memory usage and removes inactive buckets.
 */
@Component
public class RateLimiter {
    // Maximum number of distinct rate-limit buckets held in memory.
    private static final long MAX_BUCKETS = 100_000;
    // Inactive buckets are removed after this period.
    private static final Duration BUCKET_EXPIRATION = Duration.ofHours(1);
    
    // Caffeine manages buckets and bucket-key mappings
    private final Cache<BucketKey, Bucket> buckets = Caffeine.newBuilder()
        .maximumSize(MAX_BUCKETS)
        .expireAfterAccess(BUCKET_EXPIRATION)
        .build();

    /**
     * Attempts to consume one token from the specified bucket.
     *
     * @param policy unique string identifying the rate-limit policy by name
     * @param identifier client identifier, such as an IP or user ID
     * @param capacity maximum number of available tokens
     * @param refillPeriod time required to replenish the bucket (refresh the rate limit)
     * @return true if the request is allowed, false if the limit is exceeded
     */
    public boolean allow(
        Policy policy,
        String identifier
    ) {
        // ================================================== PARAMETER VALIDATION ===========================================
        Objects.requireNonNull(policy.name, "policy must not be null");
        Objects.requireNonNull(identifier, "identifier must not be null");
        Objects.requireNonNull(policy.refillPeriod, "refillPeriod must not be null");

        if (policy.name.isBlank() || identifier.isBlank()) {
            throw new IllegalArgumentException("Policy and identifier must not be blank");
        }
        if (policy.capacity <= 0 || policy.refillPeriod.isZero() || policy.refillPeriod.isNegative()) {
            throw new IllegalArgumentException("Rate-limit configuration must be positive");
        }
        // ===================================================================================================================
        
        // Create the bucket key with rate-limit settings as context so different configurations get separate buckets
        BucketKey key = new BucketKey(policy.name, identifier, policy.capacity, policy.refillPeriod);

        // Retrieve a corresponding bucket, or create a new bucket and map the key to it if one doesn't exist yet
        Bucket bucket = buckets.get(key, e -> createBucket(policy.capacity, policy.refillPeriod));

        return bucket.tryConsume(1);
    }

    private Bucket createBucket(long capacity, Duration refillPeriod) {
        // Bandwidth holds initial Bucket configurations
        Bandwidth limit = Bandwidth.builder()
            .capacity(capacity)
            .refillIntervally(capacity, refillPeriod)
            .build();

        return Bucket.builder()
            .addLimit(limit)
            .build();
    }


    private record BucketKey(
        String policy,
        String identifier,
        long capacity,
        Duration refillPeriod
    ) {}

    public record Policy(
        String name,
        long capacity,
        Duration refillPeriod
    ) {}
}
