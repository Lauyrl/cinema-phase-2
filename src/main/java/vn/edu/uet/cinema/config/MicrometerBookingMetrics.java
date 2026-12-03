package vn.edu.uet.cinema.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import vn.edu.uet.cinema.business.booking.BookingMetrics;

@Component
class MicrometerBookingMetrics implements BookingMetrics {

    private final MeterRegistry registry;
    private final Counter created;
    private final Counter seatsBooked;
    private final Counter paid;
    private final Counter abandoned;

    MicrometerBookingMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.created = Counter.builder("cinema.bookings.created")
                .description("Number of pending bookings created")
                .register(registry);
        this.seatsBooked = Counter.builder("cinema.bookings.seats.booked")
                .description("Total seats placed in pending bookings")
                .register(registry);
        this.paid = Counter.builder("cinema.bookings.paid")
                .description("Number of bookings confirmed via payment")
                .register(registry);
        this.abandoned = Counter.builder("cinema.bookings.abandoned")
                .description("Number of pending bookings abandoned by customers")
                .register(registry);
    }

    @Override
    public void recordBookingCreated(int seatCount) {
        created.increment();
        seatsBooked.increment(seatCount);
    }

    @Override
    public void recordBookingPaid() {
        paid.increment();
    }

    @Override
    public void recordBookingAbandoned() {
        abandoned.increment();
    }

    @Override
    public void recordBookingConflict(String reason) {
        registry.counter("cinema.bookings.conflicts", "reason", reason).increment();
    }
}
