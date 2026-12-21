package vn.edu.uet.cinema.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import vn.edu.uet.cinema.TestcontainersConfiguration;
import vn.edu.uet.cinema.business.PageResult;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.AccountRepository;
import vn.edu.uet.cinema.business.account.AccountService;
import vn.edu.uet.cinema.business.account.RefreshToken;
import vn.edu.uet.cinema.business.account.RefreshTokenRepository;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.AuditoriumService;
import vn.edu.uet.cinema.business.booking.Booking;
import vn.edu.uet.cinema.business.booking.BookingRepository;
import vn.edu.uet.cinema.business.booking.BookingService;
import vn.edu.uet.cinema.business.cinema.CinemaService;
import vn.edu.uet.cinema.business.movie.AgeRating;
import vn.edu.uet.cinema.business.movie.MovieService;
import vn.edu.uet.cinema.business.showtime.ShowtimeService;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class HousekeepingIntegrationTest {

	@Autowired HousekeepingRunner housekeepingRunner;
	@Autowired AccountService accounts;
	@Autowired AccountRepository accountRepo;
	@Autowired RefreshTokenRepository refreshTokenRepo;
	@Autowired CinemaService cinemas;
	@Autowired AuditoriumService auditoriums;
	@Autowired MovieService movies;
	@Autowired ShowtimeService showtimes;
	@Autowired BookingService bookings;
	@Autowired BookingRepository bookingRepo;

	@Test
	void runCleanupDeletesOnlyExpiredRefreshTokensAndLapsedPendingBookings() {
		Instant now = Instant.now();
		Account customer = verifiedCustomer();

		// Old expired refresh token (2 days ago > 1 day retention) -> should be purged
		String oldHash = "old-" + UUID.randomUUID().toString().replace("-", "");
		RefreshToken oldToken = refreshTokenRepo.save(new RefreshToken(
			UUID.randomUUID(), customer.id(), UUID.randomUUID(), oldHash,
			now.minus(9, ChronoUnit.DAYS), now.minus(2, ChronoUnit.DAYS), null));

		// Active refresh token -> must remain
		String activeHash = "act-" + UUID.randomUUID().toString().replace("-", "");
		RefreshToken activeToken = refreshTokenRepo.save(new RefreshToken(
			UUID.randomUUID(), customer.id(), UUID.randomUUID(), activeHash,
			now.minus(1, ChronoUnit.HOURS), now.plus(7, ChronoUnit.DAYS), null));

		Auditorium hall = auditoriums.create(
			cinemas.create("HK Cinema " + UUID.randomUUID(), "1 HK Street").id(),
			"Hall 1", 2, 2, List.of(), List.of());
		UUID movieId = movies.create(
			"HK Movie", "Synopsis", 90, "Drama", AgeRating.P, LocalDate.parse("2026-10-01"),
			"https://example.com/poster.jpg").id();
		UUID showtimeId = showtimes.create(movieId, hall.id(), now.plus(2, ChronoUnit.DAYS), 100_000).id();

		// Lapsed pending booking (expired 20 min ago > 5 min grace) -> should be purged
		Booking lapsed = bookings.book(customer.id(), showtimeId, List.of(hall.seats().get(0).id()),
			now.minus(30, ChronoUnit.MINUTES));

		// Live pending booking for another customer -> must remain
		Account customer2 = verifiedCustomer();
		Booking livePending = bookings.book(customer2.id(), showtimeId, List.of(hall.seats().get(1).id()), now);

		// Confirmed booking (even if created long ago) -> must remain
		Account customer3 = verifiedCustomer();
		Booking confirmed = bookings.book(customer3.id(), showtimeId, List.of(hall.seats().get(2).id()),
			now.minus(30, ChronoUnit.MINUTES));
		assertThat(bookingRepo.confirm(confirmed.id(), now.minus(25, ChronoUnit.MINUTES))).isTrue();

		HousekeepingRunner.CleanupResult result = housekeepingRunner.runCleanup(now);
		assertThat(result.lockAcquired()).isTrue();
		assertThat(result.purgedRefreshTokens()).isGreaterThanOrEqualTo(1);
		assertThat(result.purgedLapsedHolds()).isGreaterThanOrEqualTo(1);

		assertThat(refreshTokenRepo.findByTokenHash(oldToken.tokenHash())).isEmpty();
		assertThat(refreshTokenRepo.findByTokenHash(activeToken.tokenHash())).isPresent();
		assertThat(bookingRepo.findById(lapsed.id())).isEmpty();
		assertThat(bookingRepo.findById(livePending.id())).isPresent();
		assertThat(bookingRepo.findById(confirmed.id())).isPresent();
	}

	@Test
	void paginatedCustomerBookingsLoadAllBookedSeatsWithBatchSize() {
		Instant now = Instant.now();
		Account customer = verifiedCustomer();
		Auditorium hall = auditoriums.create(
			cinemas.create("Batch Cinema " + UUID.randomUUID(), "2 Batch St").id(),
			"Hall 1", 2, 2, List.of(), List.of());
		UUID movieId = movies.create(
			"Batch Movie", "Synopsis", 90, "Drama", AgeRating.P, LocalDate.parse("2026-10-01"),
			"https://example.com/poster.jpg").id();
		UUID showtimeId = showtimes.create(movieId, hall.id(), now.plus(2, ChronoUnit.DAYS), 100_000).id();

		Booking first = bookings.book(customer.id(), showtimeId,
			List.of(hall.seats().get(0).id(), hall.seats().get(1).id()), now);
		assertThat(bookingRepo.confirm(first.id(), now)).isTrue();
		Booking second = bookings.book(customer.id(), showtimeId,
			List.of(hall.seats().get(2).id()), now.plusSeconds(1));

		PageResult<Booking> page = bookingRepo.findByCustomer(customer.id(), 1, 10);
		assertThat(page.totalItems()).isEqualTo(2);
		assertThat(page.items()).extracting(Booking::id).containsExactly(second.id(), first.id());
		assertThat(page.items().get(0).seats()).hasSize(1);
		assertThat(page.items().get(1).seats()).hasSize(2);
	}

	private Account verifiedCustomer() {
		String email = "hk-" + UUID.randomUUID() + "@example.com";
		Account created = accounts.registerCustomer(email, "password123", "HK User");
		return accountRepo.save(new Account(
			created.id(), created.email(), created.passwordHash(), created.fullName(), created.role(),
			true, null, null));
	}
}
