package vn.edu.uet.cinema.persistence.booking;

import static vn.edu.uet.cinema.persistence.ConstraintViolations.hasConstraint;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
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
        private static final String BUSY_MESSAGE = "Seats are being booked by others right now, try again";

        private final BookingEntityRepository jpa;
        private final TransactionOperations transaction;
        private final MeterRegistry meterRegistry;
        private final BookingContentionProperties properties;
        private final StripedBookingQueue bookingQueue;
        private final Counter deadlockRetries;
        private final Counter fastPathRejected;

        JpaBookingRepository(BookingEntityRepository jpa, TransactionOperations transaction) {
                this(jpa, transaction, (MeterRegistry) null, defaultUniqueProperties(), null);
        }

        @Autowired
        JpaBookingRepository(
                        BookingEntityRepository jpa,
                        TransactionOperations transaction,
                        ObjectProvider<MeterRegistry> meterRegistryProvider,
                        BookingContentionProperties properties,
                        StripedBookingQueue bookingQueue) {
                this(
                                jpa,
                                transaction,
                                meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable(),
                                properties,
                                bookingQueue);
        }

        private JpaBookingRepository(
                        BookingEntityRepository jpa,
                        TransactionOperations transaction,
                        MeterRegistry meterRegistry,
                        BookingContentionProperties properties,
                        StripedBookingQueue bookingQueue) {
                this.jpa = jpa;
                this.transaction = transaction;
                this.meterRegistry = meterRegistry;
                this.properties = properties == null ? defaultUniqueProperties() : properties;
                this.bookingQueue = bookingQueue;
                this.deadlockRetries = meterRegistry == null ? null
                                : Counter.builder("cinema.bookings.deadlock.retries")
                                                .description("Number of deadlock retry attempts during booking insertion")
                                                .register(meterRegistry);
                this.fastPathRejected = meterRegistry == null ? null
                                : Counter.builder("cinema.bookings.fastpath.rejected")
                                                .description("Bookings rejected by fast-path seat occupancy check")
                                                .register(meterRegistry);
        }

        private static BookingContentionProperties defaultUniqueProperties() {
                BookingContentionProperties defaults = new BookingContentionProperties();
                defaults.setContentionStrategy(BookingContentionStrategy.UNIQUE_CONSTRAINT);
                return defaults;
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

        /** Not {@code @Transactional}: each attempt runs in its own transaction, so locks/retries stay bounded. */
        @Override
        public Booking saveNew(Booking booking, Instant now) {
                return saveNew(booking, now, properties.getContentionStrategy());
        }

        Booking saveNew(Booking booking, Instant now, BookingContentionStrategy strategy) {
                Timer.Sample sample = meterRegistry == null ? null : Timer.start(meterRegistry);
                String outcome = "success";
                try {
                        return switch (strategy) {
                                case UNIQUE_CONSTRAINT -> saveWithUniqueConstraint(booking, now);
                                case PESSIMISTIC_LOCK -> saveWithPessimisticLock(booking, now);
                                case OPTIMISTIC_LOCK -> saveWithOptimisticLock(booking, now);
                                case BOOKING_QUEUE -> saveWithBookingQueue(booking, now);
                        };
                } catch (SeatsTakenException e) {
                        outcome = "seats_taken";
                        throw e;
                } catch (ConflictException e) {
                        outcome = BUSY_MESSAGE.equals(e.getMessage()) ? "busy" : "conflict";
                        throw e;
                } catch (RuntimeException e) {
                        outcome = "error";
                        throw e;
                } finally {
                        recordAttempt(strategy, outcome, sample);
                }
        }

        private Booking saveWithUniqueConstraint(Booking booking, Instant now) {
                List<UUID> seatIds = rejectIfTakenFastPath(booking.showtimeId(), booking, now);
                return executeWithDeadlockRetry(
                                BookingContentionStrategy.UNIQUE_CONSTRAINT,
                                booking.showtimeId(),
                                () -> insertInTransaction(booking, seatIds, now, false));
        }

        private Booking saveWithPessimisticLock(Booking booking, Instant now) {
                List<UUID> seatIds = rejectIfTakenFastPath(booking.showtimeId(), booking, now);
                return executeWithDeadlockRetry(
                                BookingContentionStrategy.PESSIMISTIC_LOCK,
                                booking.showtimeId(),
                                () -> insertInTransaction(booking, seatIds, now, true));
        }

        private Booking saveWithOptimisticLock(Booking booking, Instant now) {
                List<UUID> seatIds = rejectIfTakenFastPath(booking.showtimeId(), booking, now);
                int maxAttempts = properties.getOptimisticMaxRetries();
                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                        BookingEntityRepository.ShowtimeState state = jpa.findShowtimeState(booking.showtimeId());
                        if (state == null) {
                                throw new ConflictException("Showtime no longer exists");
                        }
                        if ("CANCELLED".equals(state.getStatus())) {
                                throw new ConflictException("Showtime is Cancelled");
                        }
                        long expectedVersion = state.getVersion();
                        Booking saved = tryOptimisticInsert(booking, seatIds, now, expectedVersion);
                        if (saved != null) {
                                return saved;
                        }
                        BookingEntityRepository.ShowtimeState latest = jpa.findShowtimeState(booking.showtimeId());
                        if (latest == null) {
                                throw new ConflictException("Showtime no longer exists");
                        }
                        if ("CANCELLED".equals(latest.getStatus())) {
                                throw new ConflictException("Showtime is Cancelled");
                        }
                        List<UUID> taken = takenSeatsInOrder(booking.showtimeId(), seatIds, now);
                        if (!taken.isEmpty()) {
                                throw new SeatsTakenException(taken);
                        }
                        recordRetry(BookingContentionStrategy.OPTIMISTIC_LOCK, "optimistic_lock");
                }
                throw new ConflictException(BUSY_MESSAGE);
        }

        private Booking saveWithBookingQueue(Booking booking, Instant now) {
                List<UUID> seatIds = rejectIfTakenFastPath(booking.showtimeId(), booking, now);
                if (bookingQueue == null) {
                        return saveWithUniqueConstraint(booking, now);
                }
                return bookingQueue.execute(booking.showtimeId(), () -> {
                        List<UUID> taken = takenSeatsInOrder(booking.showtimeId(), seatIds, now);
                        if (!taken.isEmpty()) {
                                throw new SeatsTakenException(taken);
                        }
                        return executeWithDeadlockRetry(
                                        BookingContentionStrategy.BOOKING_QUEUE,
                                        booking.showtimeId(),
                                        () -> insertInTransaction(booking, seatIds, now, false));
                });
        }

        private List<UUID> rejectIfTakenFastPath(UUID showtimeId, Booking booking, Instant now) {
                List<UUID> seatIds = booking.seats().stream().map(BookedSeat::seatId).toList();
                List<UUID> taken = takenSeatsInOrder(showtimeId, seatIds, now);
                if (!taken.isEmpty()) {
                        if (fastPathRejected != null) {
                                fastPathRejected.increment();
                        }
                        throw new SeatsTakenException(taken);
                }
                return seatIds;
        }

        private Booking executeWithDeadlockRetry(
                        BookingContentionStrategy strategy,
                        UUID showtimeId,
                        Supplier<Booking> action) {
                try {
                        return action.get();
                } catch (PessimisticLockingFailureException deadlock) {
                        // Overlapping lapsed-Hold deletes can deadlock even when the two Bookings want different Seats.
                        if (deadlockRetries != null) {
                                deadlockRetries.increment();
                        }
                        recordRetry(strategy, "deadlock");
                        log.warn("Booking insert hit lock/deadlock for showtimeId={}, retrying once", showtimeId);
                        try {
                                return action.get();
                        } catch (PessimisticLockingFailureException again) {
                                log.warn("Booking insert retry failed due to lock/deadlock for showtimeId={}", showtimeId);
                                throw new ConflictException(BUSY_MESSAGE);
                        }
                }
        }

        private Booking tryOptimisticInsert(Booking booking, List<UUID> seatIds, Instant now, long expectedVersion) {
                try {
                        return transaction.execute(status -> {
                                if (jpa.bumpShowtimeVersion(booking.showtimeId(), expectedVersion) == 0) {
                                        return null;
                                }
                                jpa.deleteCustomerLapsedPending(booking.customerId(), now);
                                jpa.deleteSeatLapsedHolds(booking.showtimeId(), seatIds, now);
                                return jpa.saveAndFlush(BookingEntity.from(booking)).toBooking();
                        });
                } catch (DataIntegrityViolationException e) {
                        throw translateConstraintViolation(booking, seatIds, now, e);
                }
        }

        private Booking insertInTransaction(Booking booking, List<UUID> seatIds, Instant now, boolean lockSeats) {
                try {
                        return transaction.execute(status -> {
                                if ("CANCELLED".equals(jpa.lockShowtimeStatus(booking.showtimeId()))) {
                                        throw new ConflictException("Showtime is Cancelled");
                                }
                                if (lockSeats) {
                                        jpa.lockShowtimeSeats(booking.showtimeId(), seatIds);
                                        List<UUID> taken = takenSeatsInOrder(booking.showtimeId(), seatIds, now);
                                        if (!taken.isEmpty()) {
                                                throw new SeatsTakenException(taken);
                                        }
                                }
                                jpa.deleteCustomerLapsedPending(booking.customerId(), now);
                                jpa.deleteSeatLapsedHolds(booking.showtimeId(), seatIds, now);
                                return jpa.saveAndFlush(BookingEntity.from(booking)).toBooking();
                        });
                } catch (DataIntegrityViolationException e) {
                        throw translateConstraintViolation(booking, seatIds, now, e);
                }
        }

        private RuntimeException translateConstraintViolation(
                        Booking booking,
                        List<UUID> seatIds,
                        Instant now,
                        DataIntegrityViolationException e) {
                // The insert that loses the race fails here (ADR 0004).
                if (hasConstraint(e, "uq_booked_seat_showtime_seat")) {
                        // Rolled back by now, so the winner's Seats are visible to a fresh read. If the winner was abandoned
                        // in between, the list is empty: the Seats are free again and the client can simply retry.
                        return new SeatsTakenException(takenSeatsInOrder(booking.showtimeId(), seatIds, now));
                }
                if (hasConstraint(e, "uq_booking_customer_pending")) {
                        return new ConflictException("Customer already has a Pending Booking");
                }
                if (hasConstraint(e, "fk_booking_showtime")) {
                        return new ConflictException("Showtime no longer exists");
                }
                return e;
        }

        private List<UUID> takenSeatsInOrder(UUID showtimeId, List<UUID> seatIds, Instant now) {
                Set<UUID> taken = Set.copyOf(jpa.findTakenSeatIds(showtimeId, seatIds, now));
                if (taken.isEmpty()) {
                        return List.of();
                }
                return seatIds.stream().filter(taken::contains).toList();
        }

        private void recordAttempt(BookingContentionStrategy strategy, String outcome, Timer.Sample sample) {
                if (meterRegistry == null) {
                        return;
                }
                meterRegistry.counter(
                                "cinema.bookings.contention.attempts",
                                "strategy", strategy.name(),
                                "outcome", outcome).increment();
                if (sample != null) {
                        sample.stop(Timer.builder("cinema.bookings.contention.duration")
                                        .description("Booking persistence duration by contention strategy")
                                        .tag("strategy", strategy.name())
                                        .register(meterRegistry));
                }
        }

        private void recordRetry(BookingContentionStrategy strategy, String reason) {
                if (meterRegistry == null) {
                        return;
                }
                meterRegistry.counter(
                                "cinema.bookings.contention.retries",
                                "strategy", strategy.name(),
                                "reason", reason).increment();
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

        @Override
        @Transactional
        public int deleteLapsedHoldsBefore(Instant cutoff) {
                return jpa.deleteLapsedHoldsBefore(cutoff);
        }
}
