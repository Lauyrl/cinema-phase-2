package vn.edu.uet.cinema.persistence.payment;

import static vn.edu.uet.cinema.persistence.ConstraintViolations.hasConstraint;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.payment.PaymentRepository;
import vn.edu.uet.cinema.business.payment.PaymentStatus;
import vn.edu.uet.cinema.business.payment.PaymentTransaction;

@Repository
class JpaPaymentRepository implements PaymentRepository {

    private final PaymentTransactionEntityRepository jpa;

    JpaPaymentRepository(PaymentTransactionEntityRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    @Transactional
    public PaymentTransaction save(PaymentTransaction transaction) {
        try {
            return jpa.saveAndFlush(PaymentTransactionEntity.from(transaction)).toDomain();
        } catch (DataIntegrityViolationException e) {
            if (hasConstraint(e, "uq_payment_tx_idempotency_key")) {
                throw new ConflictException("Duplicate idempotency key");
            }
            if (hasConstraint(e, "uq_payment_tx_booking_succeeded")) {
                throw new ConflictException("Booking already has a succeeded payment");
            }
            throw e;
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentTransaction> findById(UUID id) {
        return jpa.findById(id).map(PaymentTransactionEntity::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentTransaction> findByIdempotencyKey(String idempotencyKey) {
        return jpa.findByIdempotencyKey(idempotencyKey).map(PaymentTransactionEntity::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentTransaction> findByTxnRef(String txnRef) {
        return jpa.findByTxnRef(txnRef).map(PaymentTransactionEntity::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentTransaction> findSucceededByBookingId(UUID bookingId) {
        return jpa.findFirstByBookingIdAndStatus(bookingId, PaymentStatus.SUCCEEDED)
                .map(PaymentTransactionEntity::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PaymentTransaction> findByBookingId(UUID bookingId) {
        return jpa.findByBookingIdOrderByCreatedAtDesc(bookingId).stream()
                .map(PaymentTransactionEntity::toDomain)
                .toList();
    }
}
