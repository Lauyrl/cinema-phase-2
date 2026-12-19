package vn.edu.uet.cinema.business.payment;

import java.util.List;
import java.util.UUID;

public record BookingPayments(
        UUID bookingId,
        List<PaymentTransaction> transactions,
        List<PaymentRefund> refunds) {
}
