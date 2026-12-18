package vn.edu.uet.cinema.persistence.payment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import vn.edu.uet.cinema.business.payment.PaymentStatus;

interface PaymentTransactionEntityRepository extends JpaRepository<PaymentTransactionEntity, UUID> {

    Optional<PaymentTransactionEntity> findByIdempotencyKey(String idempotencyKey);

    Optional<PaymentTransactionEntity> findByTxnRef(String txnRef);

    Optional<PaymentTransactionEntity> findFirstByBookingIdAndStatus(UUID bookingId, PaymentStatus status);

    List<PaymentTransactionEntity> findByBookingIdOrderByCreatedAtDesc(UUID bookingId);
}
