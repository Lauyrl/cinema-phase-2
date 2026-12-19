package vn.edu.uet.cinema.persistence.payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface PaymentRefundEntityRepository extends JpaRepository<PaymentRefundEntity, UUID> {

    Optional<PaymentRefundEntity> findByIdempotencyKey(String idempotencyKey);

    List<PaymentRefundEntity> findByBookingIdOrderByCreatedAtDesc(UUID bookingId);

    @Query(nativeQuery = true, value = """
            SELECT * FROM payment_refund
            WHERE status = 'PENDING' AND next_retry_at <= :now
            ORDER BY next_retry_at ASC, created_at ASC
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """)
    List<PaymentRefundEntity> lockDuePending(@Param("now") Instant now, @Param("batchSize") int batchSize);

    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO payment_refund (
                id, booking_id, payment_transaction_id, provider, idempotency_key,
                amount, status, attempts, next_retry_at, provider_refund_ref, last_error, created_at, updated_at
            )
            VALUES (
                :id, :bookingId, :paymentTransactionId, :provider, :idempotencyKey,
                :amount, :status, :attempts, :nextRetryAt, :providerRefundRef, :lastError, :createdAt, :updatedAt
            )
            ON CONFLICT (idempotency_key) DO NOTHING
            """)
    void insertIfAbsent(
            @Param("id") UUID id,
            @Param("bookingId") UUID bookingId,
            @Param("paymentTransactionId") UUID paymentTransactionId,
            @Param("provider") String provider,
            @Param("idempotencyKey") String idempotencyKey,
            @Param("amount") long amount,
            @Param("status") String status,
            @Param("attempts") int attempts,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("providerRefundRef") String providerRefundRef,
            @Param("lastError") String lastError,
            @Param("createdAt") Instant createdAt,
            @Param("updatedAt") Instant updatedAt);
}
