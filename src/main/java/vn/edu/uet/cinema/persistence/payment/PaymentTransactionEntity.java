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
import vn.edu.uet.cinema.business.payment.PaymentStatus;
import vn.edu.uet.cinema.business.payment.PaymentTransaction;

@Entity
@Table(name = "payment_transaction")
class PaymentTransactionEntity {

    @Id
    private UUID id;

    @Column(name = "booking_id", nullable = false)
    private UUID bookingId;

    @Column(name = "customer_id", nullable = false)
    private UUID customerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentProvider provider;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    @Column(name = "txn_ref", nullable = false, length = 64)
    private String txnRef;

    @Column(nullable = false)
    private long amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentStatus status;

    @Column(name = "payment_url", columnDefinition = "text")
    private String paymentUrl;

    @Column(name = "provider_transaction_no", length = 128)
    private String providerTransactionNo;

    @Column(name = "provider_pay_date", length = 20)
    private String providerPayDate;

    @Column(name = "failure_reason", length = 255)
    private String failureReason;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentTransactionEntity() {
    }

    static PaymentTransactionEntity from(PaymentTransaction tx) {
        PaymentTransactionEntity entity = new PaymentTransactionEntity();
        entity.id = tx.id();
        entity.bookingId = tx.bookingId();
        entity.customerId = tx.customerId();
        entity.provider = tx.provider();
        entity.idempotencyKey = tx.idempotencyKey();
        entity.txnRef = tx.txnRef();
        entity.amount = tx.amount();
        entity.status = tx.status();
        entity.paymentUrl = tx.paymentUrl();
        entity.providerTransactionNo = tx.providerTransactionNo();
        entity.providerPayDate = tx.providerPayDate();
        entity.failureReason = tx.failureReason();
        entity.createdAt = tx.createdAt();
        entity.updatedAt = tx.updatedAt();
        return entity;
    }

    PaymentTransaction toDomain() {
        return new PaymentTransaction(
                id,
                bookingId,
                customerId,
                provider,
                idempotencyKey,
                txnRef,
                amount,
                status,
                paymentUrl,
                providerTransactionNo,
                providerPayDate,
                failureReason,
                createdAt,
                updatedAt);
    }
}
