package vn.edu.uet.cinema.business.payment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository {

    PaymentTransaction save(PaymentTransaction transaction);

    Optional<PaymentTransaction> findById(UUID id);

    Optional<PaymentTransaction> findByIdempotencyKey(String idempotencyKey);

    Optional<PaymentTransaction> findByTxnRef(String txnRef);

    Optional<PaymentTransaction> findSucceededByBookingId(UUID bookingId);

    List<PaymentTransaction> findByBookingId(UUID bookingId);
}
