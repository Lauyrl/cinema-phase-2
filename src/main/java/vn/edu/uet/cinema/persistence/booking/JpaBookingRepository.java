package vn.edu.uet.cinema.persistence.booking;

import static vn.edu.uet.cinema.persistence.ConstraintViolations.hasConstraint;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.PageResult;
import vn.edu.uet.cinema.business.booking.BookedSeat;
import vn.edu.uet.cinema.business.booking.Booking;
import vn.edu.uet.cinema.business.booking.BookingRepository;
import vn.edu.uet.cinema.business.booking.SeatsTakenException;

@Repository
class JpaBookingRepository implements BookingRepository {

        private static final Logger log = LoggerFactory.getLogger(JpaBookingRepository.class);

        private final BookingEntityRepository jpa;
        private final TransactionOperations transaction;
        private final Counter deadlockRetries;

        JpaBookingRepository(BookingEntityRepository jpa, TransactionOperations transaction) {
                this(jpa, transaction, null);
        }

        @Autowired
        JpaBookingRepository(BookingEntityRepository jpa, TransactionOperations transaction,
                        ObjectProvider<MeterRegistry> meterRegistry) {
                this.jpa = jpa;
                this.transaction = transaction;
                MeterRegistry registry = meterRegistry == null ? null : meterRegistry.getIfAvailable();
                this.deadlockRetries = registry == null ? null
                        : Counter.builder("cinema.bookings.deadlock.retries")
                                .description("Number of deadlock retry attempts during booking insertion")
                                .register(registry);
        }

        @Override
        @Transactional(readOnly = true)
        public Optional<Booking> findById(UUID id) {
                return jpa.findById(id).map(BookingEntity::toBooking);
        }

        @Override
        @Transactional(readOnly = true)
        public List<Booking> findByCustomer(UUID customerId) {
                return jpa.findByCustomerIdOrderByCreatedAtDesc(customerId).stream().map(BookingEntity::toBooking).toList();
        }

        @Override
        @Transactional(readOnly = true)
        public PageResult<Booking> findByCustomer(UUID customerId, int page, int size) {
                int zeroBasedPage = Math.max(page, 1) - 1;
                Pageable pageable = PageRequest.of(
                        zeroBasedPage,
                        size,
                        Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("id")));
                Page<BookingEntity> result = jpa.findByCustomerId(customerId, pageable);
                List<Booking> items = result.getContent().stream().map(BookingEntity::toBooking).toList();
                return PageResult.of(items, page, size, result.getTotalElements());
        }

        @Override
        @Transactional(readOnly = true)
        public Optional<Booking> findLivePending(UUID customerId, Instant now) {
                return jpa.findLivePending(customerId, now).map(BookingEntity::toBooking);
        }

        /** Not {@code @Transactional}: each attempt runs in its own transaction, so a deadlock loser can retry. */
        @Override
        public Booking saveNew(Booking booking, Instant now) {
                List<UUID> seatIds = booking.seats().stream().map(BookedSeat::seatId).toList();
                List<UUID> taken = takenSeatsInOrder(booking.showtimeId(), seatIds, now);
                if (!taken.isEmpty()) {
                        throw new SeatsTakenException(taken);
                }
                try {
                        return insert(booking, seatIds, now);
                } catch (PessimisticLockingFailureException deadlock) {
                        // Overlapping lapsed-Hold deletes can deadlock even when the two Bookings want different Seats.
                        if (deadlockRetries != null) {
                                deadlockRetries.increment();
                        }
                        log.warn("Booking insert hit lock/deadlock for showtimeId={}, retrying once",
                                booking.showtimeId());
                        try {
                                return insert(booking, seatIds, now);
                        } catch (PessimisticLockingFailureException again) {
                                log.warn("Booking insert retry failed due to lock/deadlock for showtimeId={}",
                                        booking.showtimeId());
                                throw new ConflictException("Seats are being booked by others right now, try again");
                        }
                }
        }

        private Booking insert(Booking booking, List<UUID> seatIds, Instant now) {
                try {
                        return transaction.execute(status -> {
                                if ("CANCELLED".equals(jpa.lockShowtimeStatus(booking.showtimeId()))) {
                                        throw new ConflictException("Showtime is Cancelled");
                                }
                                jpa.deleteCustomerLapsedPending(booking.customerId(), now);
                                jpa.deleteSeatLapsedHolds(booking.showtimeId(), seatIds, now);
                                return jpa.saveAndFlush(BookingEntity.from(booking)).toBooking();
                        });
                } catch (DataIntegrityViolationException e) {
                        // The insert that loses the race fails here (ADR 0004).
                        if (hasConstraint(e, "uq_booked_seat_showtime_seat")) {
                                // Rolled back by now, so the winner's Seats are visible to a fresh read. If the winner was abandoned
                                // in between, the list is empty: the Seats are free again and the client can simply retry.
                                throw new SeatsTakenException(takenSeatsInOrder(booking.showtimeId(), seatIds, now));
                        }
                        if (hasConstraint(e, "uq_booking_customer_pending")) {
                                throw new ConflictException("Customer already has a Pending Booking");
                        }
                        if (hasConstraint(e, "fk_booking_showtime")) {
                                throw new ConflictException("Showtime no longer exists");
                        }
                        throw e;
                }
        }

        private List<UUID> takenSeatsInOrder(UUID showtimeId, List<UUID> seatIds, Instant now) {
                Set<UUID> taken = Set.copyOf(jpa.findTakenSeatIds(showtimeId, seatIds, now));
                if (taken.isEmpty()) {
                        return List.of();
                }
                return seatIds.stream().filter(taken::contains).toList();
        }

        @Override
        @Transactional
        public boolean confirm(UUID id, Instant now) {
                return jpa.confirm(id, now) == 1;
        }

        @Override
        @Transactional
        public boolean deletePending(UUID id) {
                return jpa.deletePending(id) == 1;
        }
}