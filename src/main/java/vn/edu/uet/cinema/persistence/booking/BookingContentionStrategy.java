package vn.edu.uet.cinema.persistence.booking;

/**
 * Concurrency control strategies for settling seat contention when creating bookings.
 */
public enum BookingContentionStrategy {
    UNIQUE_CONSTRAINT,
    PESSIMISTIC_LOCK,
    OPTIMISTIC_LOCK,
    BOOKING_QUEUE
}
