package vn.edu.uet.cinema.persistence.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import vn.edu.uet.cinema.TestcontainersConfiguration;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.NotFoundException;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.AccountRepository;
import vn.edu.uet.cinema.business.account.AccountService;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.AuditoriumRepository;
import vn.edu.uet.cinema.business.auditorium.AuditoriumService;
import vn.edu.uet.cinema.business.booking.BookedSeat;
import vn.edu.uet.cinema.business.booking.Booking;
import vn.edu.uet.cinema.business.booking.BookingService;
import vn.edu.uet.cinema.business.booking.BookingStatus;
import vn.edu.uet.cinema.business.booking.SeatsTakenException;
import vn.edu.uet.cinema.business.cinema.CinemaService;
import vn.edu.uet.cinema.business.movie.AgeRating;
import vn.edu.uet.cinema.business.movie.MovieService;
import vn.edu.uet.cinema.business.showtime.CancellationReason;
import vn.edu.uet.cinema.business.showtime.SeatOccupancyReader;
import vn.edu.uet.cinema.business.showtime.SeatStatus;
import vn.edu.uet.cinema.business.showtime.ShowtimeService;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BookingContentionStrategiesTest {

    @Autowired JpaBookingRepository repository;
    @Autowired BookingService bookings;
    @Autowired SeatOccupancyReader occupancy;
    @Autowired AccountService accounts;
    @Autowired AccountRepository accountRepo;
    @Autowired MovieService movies;
    @Autowired CinemaService cinemas;
    @Autowired AuditoriumService auditoriums;
    @Autowired AuditoriumRepository auditoriumRepository;
    @Autowired ShowtimeService showtimes;
    @Autowired MeterRegistry meterRegistry;

    @ParameterizedTest
    @EnumSource(BookingContentionStrategy.class)
    void concurrentMultiSeatContentionHasOneWinnerAndPreservesSeatOrder(BookingContentionStrategy strategy)
            throws Exception {
        int threads = 10;
        Auditorium hall = auditorium(2, 2);
        UUID showtimeId = showtime(hall);
        UUID a = hall.seats().get(0).id();
        UUID b = hall.seats().get(1).id();
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Boolean>> attempts = IntStream.range(0, threads).<Callable<Boolean>>mapToObj(i -> {
            UUID customerId = customer();
            List<UUID> seatIds = i % 2 == 0 ? List.of(a, b) : List.of(b, a);
            return () -> {
                start.await();
                Instant now = Instant.now();
                Booking candidate = pendingBooking(customerId, showtimeId, seatIds, now);
                try {
                    repository.saveNew(candidate, now, strategy);
                    return true;
                } catch (SeatsTakenException seatsTaken) {
                    assertThat(seatsTaken.seatIds()).containsExactlyElementsOf(seatIds);
                    return false;
                }
            };
        }).toList();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = attempts.stream().map(pool::submit).toList();
            start.countDown();
            long winners = 0;
            for (Future<Boolean> result : results) {
                winners += result.get() ? 1 : 0;
            }
            assertThat(winners).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(occupancy.statuses(showtimeId, Instant.now()))
                .containsOnly(Map.entry(a, SeatStatus.HELD), Map.entry(b, SeatStatus.HELD));
    }

    @ParameterizedTest
    @EnumSource(BookingContentionStrategy.class)
    void lapsedHoldCleanupAndCancelledShowtimeGuardWorkUnderEveryStrategy(BookingContentionStrategy strategy) {
        Auditorium hall = auditorium(2, 2);
        UUID showtimeId = showtime(hall);
        UUID seatA = hall.seats().get(0).id();
        UUID seatB = hall.seats().get(1).id();
        UUID seatC = hall.seats().get(2).id();
        Instant now = Instant.now();
        Instant elevenMinutesAgo = now.minus(11, ChronoUnit.MINUTES);

        UUID otherCustomer = customer();
        repository.saveNew(pendingBooking(otherCustomer, showtimeId, List.of(seatA), elevenMinutesAgo),
                elevenMinutesAgo, strategy);

        UUID mainCustomer = customer();
        repository.saveNew(pendingBooking(mainCustomer, showtimeId, List.of(seatB), elevenMinutesAgo),
                elevenMinutesAgo, strategy);

        Booking rebooked = repository.saveNew(
                pendingBooking(mainCustomer, showtimeId, List.of(seatA, seatC), now), now, strategy);
        assertThat(rebooked.seats()).extracting(BookedSeat::seatId).containsExactlyInAnyOrder(seatA, seatC);
        assertThat(repository.findLivePending(otherCustomer, elevenMinutesAgo)).isEmpty();

        Auditorium cancelledHall = auditorium(2, 2);
        UUID cancelledShowtimeId = showtime(cancelledHall);
        showtimes.cancel(cancelledShowtimeId, CancellationReason.EMERGENCY, null, now);
        Booking late = pendingBooking(customer(), cancelledShowtimeId, List.of(cancelledHall.seats().get(0).id()), now);
        assertThatThrownBy(() -> repository.saveNew(late, now, strategy))
                .isInstanceOf(ConflictException.class)
                .hasMessage("Showtime is Cancelled");
    }

    @ParameterizedTest
    @EnumSource(BookingContentionStrategy.class)
    void noBookingOutlivesConcurrentShowtimeCancellation(BookingContentionStrategy strategy) throws Exception {
        Auditorium hall = auditorium(3, 4);
        UUID showtimeId = showtime(hall);
        List<UUID> customers = hall.seats().stream().map(seat -> customer()).toList();
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Void>> work = new ArrayList<>();
        for (int i = 0; i < customers.size(); i++) {
            UUID customerId = customers.get(i);
            UUID seatId = hall.seats().get(i).id();
            work.add(() -> {
                start.await();
                Instant now = Instant.now();
                try {
                    Booking saved = repository.saveNew(
                            pendingBooking(customerId, showtimeId, List.of(seatId), now), now, strategy);
                    bookings.pay(customerId, saved.id(), Instant.now());
                } catch (ConflictException | NotFoundException cancelledMeanwhile) {
                    // Expected when cancel wins or runs concurrently.
                }
                return null;
            });
        }
        work.add(() -> {
            start.await();
            Thread.sleep(ThreadLocalRandom.current().nextInt(25));
            showtimes.cancel(showtimeId, CancellationReason.POWER_OUTAGE, null, Instant.now());
            return null;
        });

        ExecutorService pool = Executors.newFixedThreadPool(work.size());
        try {
            List<Future<Void>> results = work.stream().map(pool::submit).toList();
            start.countDown();
            for (Future<Void> result : results) {
                result.get();
            }
        } finally {
            pool.shutdownNow();
        }
        List<BookingStatus> left = customers.stream().flatMap(c -> bookings.list(c).stream())
                .map(Booking::status).toList();
        assertThat(left).doesNotContain(BookingStatus.PENDING, BookingStatus.CONFIRMED);
    }

    @Test
    void fastPathRejectionIncrementsMetricAndPreservesRequestedSeatOrder() {
        Auditorium hall = auditorium(2, 2);
        UUID showtimeId = showtime(hall);
        UUID seatA = hall.seats().get(0).id();
        UUID seatB = hall.seats().get(1).id();
        UUID seatC = hall.seats().get(2).id();
        Instant now = Instant.now();

        repository.saveNew(pendingBooking(customer(), showtimeId, List.of(seatA, seatB), now), now);
        double before = meterRegistry.counter("cinema.bookings.fastpath.rejected").count();

        assertThatThrownBy(() -> repository.saveNew(
                pendingBooking(customer(), showtimeId, List.of(seatC, seatB, seatA), now), now))
                .isInstanceOfSatisfying(SeatsTakenException.class,
                        e -> assertThat(e.seatIds()).containsExactly(seatB, seatA));

        double after = meterRegistry.counter("cinema.bookings.fastpath.rejected").count();
        assertThat(after).isEqualTo(before + 1.0);
    }

    @Test
    void auditoriumLayoutCacheReturnsLayoutAndEvictsOnDelete() {
        Auditorium hall = auditorium(2, 2);
        Auditorium firstRead = auditoriumRepository.findById(hall.id()).orElseThrow();
        Auditorium secondRead = auditoriumRepository.findById(hall.id()).orElseThrow();
        assertThat(secondRead).isSameAs(firstRead);

        auditoriumRepository.deleteById(hall.id());
        assertThat(auditoriumRepository.findById(hall.id())).isEmpty();
    }

    private static Booking pendingBooking(UUID customerId, UUID showtimeId, List<UUID> seatIds, Instant now) {
        List<BookedSeat> seats = seatIds.stream().map(id -> new BookedSeat(id, 100_000)).toList();
        return new Booking(UUID.randomUUID(), customerId, showtimeId, BookingStatus.PENDING, now,
                now.plus(10, ChronoUnit.MINUTES), seats);
    }

    private UUID customer() {
        Account registered = accounts.registerCustomer("contention-" + UUID.randomUUID() + "@example.com",
                "password123", "User");
        accountRepo.save(new Account(registered.id(), registered.email(), registered.passwordHash(),
                registered.fullName(), registered.role(), true, null, null));
        return registered.id();
    }

    private Auditorium auditorium(int rows, int seatsPerRow) {
        UUID cinemaId = cinemas.create("Cinema " + UUID.randomUUID(), "Address").id();
        return auditoriums.create(cinemaId, "Hall", rows, seatsPerRow, List.of(), List.of());
    }

    private UUID showtime(Auditorium hall) {
        UUID movieId = movies.create("Film", "Synopsis", 90, "Drama", AgeRating.P, LocalDate.parse("2026-09-01"),
                "poster").id();
        return showtimes.create(movieId, hall.id(), Instant.now().plus(1, ChronoUnit.DAYS), 100_000).id();
    }
}
