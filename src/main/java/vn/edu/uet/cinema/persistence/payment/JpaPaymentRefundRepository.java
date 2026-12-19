package vn.edu.uet.cinema.persistence.payment;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.uet.cinema.business.payment.PaymentRefund;
import vn.edu.uet.cinema.business.payment.PaymentRefundRepository;

@Repository
class JpaPaymentRefundRepository implements PaymentRefundRepository {

    private final PaymentRefundEntityRepository jpa;

    JpaPaymentRefundRepository(PaymentRefundEntityRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    @Transactional
    public PaymentRefund save(PaymentRefund refund) {
        return jpa.saveAndFlush(PaymentRefundEntity.from(refund)).toDomain();
    }

    @Override
    @Transactional
    public PaymentRefund saveIfAbsentByIdempotencyKey(PaymentRefund refund) {
        jpa.insertIfAbsent(
                refund.id(),
                refund.bookingId(),
                refund.paymentTransactionId(),
                refund.provider().name(),
                refund.idempotencyKey(),
                refund.amount(),
                refund.status().name(),
                refund.attempts(),
                refund.nextRetryAt(),
                refund.providerRefundRef(),
                refund.lastError(),
                refund.createdAt(),
                refund.updatedAt());
        return jpa.findByIdempotencyKey(refund.idempotencyKey()).orElseThrow().toDomain();
    }

    @Override
    @Transactional(readOnly = true)
    public List<PaymentRefund> findByBookingId(UUID bookingId) {
        return jpa.findByBookingIdOrderByCreatedAtDesc(bookingId).stream()
                .map(PaymentRefundEntity::toDomain)
                .toList();
    }

    @Override
    @Transactional
    public List<PaymentRefund> claimDuePending(Instant now, Instant leaseUntil, int batchSize) {
        List<PaymentRefundEntity> due = jpa.lockDuePending(now, batchSize);
        if (due.isEmpty()) {
            return List.of();
        }
        due.forEach(entity -> entity.markClaimed(leaseUntil, now));
        return jpa.saveAllAndFlush(due).stream().map(PaymentRefundEntity::toDomain).toList();
    }
}
