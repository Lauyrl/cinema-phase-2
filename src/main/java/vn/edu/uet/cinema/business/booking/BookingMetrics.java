package vn.edu.uet.cinema.business.booking;

/**
 * Domain metrics port for booking lifecycle events, kept framework-free per ADR 0001.
 */
public interface BookingMetrics {

    BookingMetrics NOOP = new BookingMetrics() {
        @Override
        public void recordBookingCreated(int seatCount) {
        }

        @Override
        public void recordBookingPaid() {
        }

        @Override
        public void recordBookingAbandoned() {
        }

        @Override
        public void recordBookingConflict(String reason) {
        }
    };

    void recordBookingCreated(int seatCount);

    void recordBookingPaid();

    void recordBookingAbandoned();

    void recordBookingConflict(String reason);
}
