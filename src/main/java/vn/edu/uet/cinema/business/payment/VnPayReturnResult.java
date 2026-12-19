package vn.edu.uet.cinema.business.payment;

import java.util.UUID;
import vn.edu.uet.cinema.business.booking.BookingStatus;

public record VnPayReturnResult(
        String txnRef,
        UUID bookingId,
        PaymentStatus paymentStatus,
        BookingStatus bookingStatus,
        String responseCode,
        long amount,
        String message) {
}
