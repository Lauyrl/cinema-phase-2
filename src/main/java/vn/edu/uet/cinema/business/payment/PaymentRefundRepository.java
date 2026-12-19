package vn.edu.uet.cinema.business.payment;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface PaymentRefundRepository {

    PaymentRefund save(PaymentRefund refund);

    PaymentRefund saveIfAbsentByIdempotencyKey(PaymentRefund refund);

    List<PaymentRefund> findByBookingId(UUID bookingId);

    List<PaymentRefund> claimDuePending(Instant now, Instant leaseUntil, int batchSize);
}
