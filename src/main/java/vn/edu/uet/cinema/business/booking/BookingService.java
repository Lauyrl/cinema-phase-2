package vn.edu.uet.cinema.business.booking;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.NotFoundException;
import vn.edu.uet.cinema.business.PageResult;
import vn.edu.uet.cinema.business.showtime.PricedSeat;
import vn.edu.uet.cinema.business.showtime.Showtime;
import vn.edu.uet.cinema.business.showtime.ShowtimeService;

public class BookingService {

        private static final Duration HOLD = Duration.ofMinutes(10);
        private static final int MAX_SEATS = 8;

        private final ShowtimeService showtimes;
        private final BookingRepository bookings;
        private final BookingMetrics metrics;

        public BookingService(ShowtimeService showtimes, BookingRepository bookings) {
                this(showtimes, bookings, BookingMetrics.NOOP);
        }

        public BookingService(ShowtimeService showtimes, BookingRepository bookings, BookingMetrics metrics) {
                this.showtimes = showtimes;
                this.bookings = bookings;
                this.metrics = metrics == null ? BookingMetrics.NOOP : metrics;
        }

        public Booking book(UUID customerId, UUID showtimeId, List<UUID> seatIds, Instant now) {
                if (seatIds.isEmpty() || seatIds.size() > MAX_SEATS) {
                        throw new InvalidBookingException("A Booking has 1 to " + MAX_SEATS + " Seats");
                }
                if (Set.copyOf(seatIds).size() != seatIds.size()) {
                        throw new InvalidBookingException("Duplicate seatIds");
                }
                Showtime showtime;
                try {
                        showtime = showtimes.getScheduled(showtimeId);
                } catch (ConflictException e) {
                        metrics.recordBookingConflict("showtime_cancelled");
                        throw e;
                }
                if (!now.isBefore(showtime.startsAt())) {
                        metrics.recordBookingConflict("showtime_started");
                        throw new ConflictException("Showtime has already started");
                }
                Map<UUID, PricedSeat> seats = showtimes.pricedSeats(showtime);
                List<BookedSeat> booked = seatIds.stream().map(id -> {
                        PricedSeat seat = seats.get(id);
                        if (seat == null) {
                                throw new InvalidBookingException("Seat " + id + " is not in the Showtime's Auditorium");
                        }
                        return new BookedSeat(id, seat.price());
                }).toList();
                bookings.findLivePending(customerId, now).ifPresent(pending -> {
                        metrics.recordBookingConflict("pending_exists");
                        throw new ConflictException("Customer already has a Pending Booking " + pending.id());
                });
                Booking saved;
                try {
                        saved = bookings.saveNew(new Booking(UUID.randomUUID(), customerId, showtimeId, BookingStatus.PENDING,
                                now, now.plus(HOLD), booked), now);
                } catch (SeatsTakenException e) {
                        metrics.recordBookingConflict("seats_taken");
                        throw e;
                } catch (ConflictException e) {
                        metrics.recordBookingConflict(classifyConflict(e));
                        throw e;
                }
                metrics.recordBookingCreated(booked.size());
                return saved;
        }

        /** The Customer's own Bookings, newest first. */
        public List<Booking> list(UUID customerId) {
                return bookings.findByCustomer(customerId);
        }

        /** The Customer's own Bookings, newest first, paginated. */
        public PageResult<Booking> list(UUID customerId, int page, int size) {
                int normalizedPage = PageResult.normalizePage(page);
                int normalizedSize = PageResult.normalizeSize(size);
                return bookings.findByCustomer(customerId, normalizedPage, normalizedSize);
        }

        /** Someone else's Booking is reported as not found. */
        public Booking get(UUID customerId, UUID id) {
                return bookings.findById(id).filter(booking -> booking.customerId().equals(customerId))
                        .orElseThrow(() -> new NotFoundException("Booking not found"));
        }

        /** Simulated payment: always succeeds, so only the Hold decides. Paying a Confirmed Booking returns it. */
        public Booking pay(UUID customerId, UUID id, Instant now) {
                Booking booking = get(customerId, id);
                if (booking.statusAt(now) == BookingStatus.PENDING && bookings.confirm(id, now)) {
                        metrics.recordBookingPaid();
                        return booking.confirmed();
                }
                // Not confirmed by us: it was already, or a concurrent payment just did, or the Hold has lapsed.
                Booking current = get(customerId, id);
                BookingStatus status = current.statusAt(now);
                if (status != BookingStatus.CONFIRMED) {
                        metrics.recordBookingConflict("hold_expired");
                        throw new ConflictException("Booking is " + status + ", only a Pending Booking can be paid");
                }
                return current;
        }

        /** An Expired Booking can be abandoned too: it is removed like any lapsed Hold. */
        public void abandon(UUID customerId, UUID id) {
                if (get(customerId, id).status() == BookingStatus.PENDING && bookings.deletePending(id)) {
                        metrics.recordBookingAbandoned();
                        return;
                }
                // Nothing deleted: it is Confirmed or Refunded, was paid just now, or is already gone (then this is 404).
                BookingStatus status = get(customerId, id).status();
                metrics.recordBookingConflict("abandon_non_pending");
                throw new ConflictException("Booking is " + status + ", only a Pending Booking can be abandoned");
        }

        private static String classifyConflict(ConflictException e) {
                String message = e.getMessage();
                if (message == null) {
                        return "other";
                }
                if (message.contains("Cancelled")) {
                        return "showtime_cancelled";
                }
                if (message.contains("Pending Booking")) {
                        return "pending_exists";
                }
                if (message.contains("try again")) {
                        return "deadlock";
                }
                return "other";
        }
}