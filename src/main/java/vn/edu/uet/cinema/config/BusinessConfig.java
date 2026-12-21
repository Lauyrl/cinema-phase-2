package vn.edu.uet.cinema.config;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.uet.cinema.business.account.AccountRepository;
import vn.edu.uet.cinema.business.account.AccountService;
import vn.edu.uet.cinema.business.account.PasswordHasher;
import vn.edu.uet.cinema.business.account.RefreshTokenRepository;
import vn.edu.uet.cinema.business.account.RefreshTokenService;
import vn.edu.uet.cinema.business.account.VerificationEmailSender;
import vn.edu.uet.cinema.business.audit.AuditLogRepository;
import vn.edu.uet.cinema.business.audit.AuditLogService;
import vn.edu.uet.cinema.business.auditorium.AuditoriumRepository;
import vn.edu.uet.cinema.business.auditorium.AuditoriumService;
import vn.edu.uet.cinema.business.booking.BookingMetrics;
import vn.edu.uet.cinema.business.booking.BookingRepository;
import vn.edu.uet.cinema.business.booking.BookingService;
import vn.edu.uet.cinema.business.cinema.CinemaRepository;
import vn.edu.uet.cinema.business.cinema.CinemaService;
import vn.edu.uet.cinema.business.movie.MovieRepository;
import vn.edu.uet.cinema.business.movie.MovieService;
import vn.edu.uet.cinema.business.showtime.SeatOccupancyReader;
import vn.edu.uet.cinema.business.showtime.ShowtimeRepository;
import vn.edu.uet.cinema.business.showtime.ShowtimeService;

/** Business services carry no Spring annotations (ADR 0001), so they are wired here. */
@Configuration
class BusinessConfig {

    @Bean
    VerificationEmailSender verificationEmailSender(
            @Value("${app.base-url:http://localhost:8080}") String baseUrl,
            @Value("${app.auth.log-verification-token:false}") boolean logVerificationToken) {
        return new LoggingVerificationEmailSender(baseUrl, logVerificationToken);
    }

    @Bean
    AccountService accountService(AccountRepository accounts, PasswordHasher passwordHasher,
            VerificationEmailSender verificationEmailSender) {
        return new AccountService(accounts, passwordHasher, verificationEmailSender);
    }

    @Bean
    RefreshTokenService refreshTokenService(RefreshTokenRepository refreshTokens, AccountRepository accounts,
            @Value("${app.jwt.refresh-ttl:P7D}") Duration refreshTtl) {
        return new RefreshTokenService(refreshTokens, accounts, refreshTtl);
    }

    @Bean
    AuditLogService auditLogService(AuditLogRepository logs) {
        return new AuditLogService(logs);
    }

    @Bean
    MovieService movieService(MovieRepository movies, ShowtimeRepository showtimes) {
        return new MovieService(movies, showtimes);
    }

    @Bean
    CinemaService cinemaService(CinemaRepository cinemas, AuditoriumRepository auditoriums) {
        return new CinemaService(cinemas, auditoriums);
    }

    @Bean
    AuditoriumService auditoriumService(CinemaService cinemas, AuditoriumRepository auditoriums,
            ShowtimeRepository showtimes) {
        return new AuditoriumService(cinemas, auditoriums, showtimes);
    }

    @Bean
    ShowtimeService showtimeService(MovieService movies, AuditoriumService auditoriums, ShowtimeRepository showtimes,
            SeatOccupancyReader occupancy) {
        return new ShowtimeService(movies, auditoriums, showtimes, occupancy);
    }

    @Bean
    BookingService bookingService(ShowtimeService showtimes, AccountRepository accounts, BookingRepository bookings,
            BookingMetrics metrics) {
        return new BookingService(showtimes, accounts, bookings, metrics);
    }

    /** Seeds the initial Admin from ADMIN_EMAIL / ADMIN_PASSWORD only when no Admin exists yet. */
    @Bean
    ApplicationRunner adminBootstrap(AccountService accounts, @Value("${app.admin.email}") String email,
            @Value("${app.admin.password}") String password) {
        return args -> accounts.ensureAdmin(email, password);
    }
}
