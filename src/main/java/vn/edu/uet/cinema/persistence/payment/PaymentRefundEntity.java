package vn.edu.uet.cinema.persistence.payment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import vn.edu.uet.cinema.business.payment.PaymentProvider;
import vn.edu.uet.cinema.business.payment.PaymentRefund;
import vn.edu.uet.cinema.business.payment.RefundStatus;

@Entity
@Table(name = "payment_refund")
class PaymentRefundEntity {

    @Id
    private UUID id;

    @Column(name = "booking_id", nullable = false)
    private UUID bookingId;

    @Column(name = "payment_transaction_id", nullable = false)
    private UUID paymentTransactionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentProvider provider;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    @Column(nullable = false)
    private long amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private RefundStatus status;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "next_retry_at", nullable = false)
    private Instant nextRetryAt;

    @Column(name = "provider_refund_ref", length = 128)
    private String providerRefundRef;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentRefundEntity() {
    }

    static PaymentRefundEntity from(PaymentRefund refund) {
        PaymentRefundEntity entity = new PaymentRefundEntity();
        entity.id = refund.id();
        entity.bookingId = refund.bookingId();
        entity.paymentTransactionId = refund.paymentTransactionId();
        entity.provider = refund.provider();
        entity.idempotencyKey = refund.idempotencyKey();
        entity.amount = refund.amount();
        entity.status = refund.status();
        entity.attempts = refund.attempts();
        entity.nextRetryAt = refund.nextRetryAt();
        entity.providerRefundRef = refund.providerRefundRef();
        entity.lastError = refund.lastError();
        entity.createdAt = refund.createdAt();
        entity.updatedAt = refund.updatedAt();
        return entity;
    }

    void markClaimed(Instant leaseUntil, Instant now) {
        this.attempts += 1;
        this.nextRetryAt = leaseUntil;
        this.updatedAt = now;
    }

    PaymentRefund toDomain() {
        return new PaymentRefund(
                id,
                bookingId,
                paymentTransactionId,
                provider,
                idempotencyKey,
                amount,
                status,
                attempts,
                nextRetryAt,
                providerRefundRef,
                lastError,
                createdAt,
                updatedAt);
    }
}
