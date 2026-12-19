package vn.edu.uet.cinema.business.payment;

import vn.edu.uet.cinema.business.booking.Booking;

public record PaymentResult(
        Booking booking,
        PaymentTransaction transaction) {
}
