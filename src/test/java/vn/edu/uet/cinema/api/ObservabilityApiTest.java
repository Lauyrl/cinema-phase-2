package vn.edu.uet.cinema.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.uet.cinema.TestcontainersConfiguration;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.AccountRepository;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.AuditoriumService;
import vn.edu.uet.cinema.business.cinema.CinemaService;
import vn.edu.uet.cinema.business.movie.AgeRating;
import vn.edu.uet.cinema.business.movie.MovieService;
import vn.edu.uet.cinema.business.showtime.ShowtimeService;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ObservabilityApiTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    MovieService movies;

    @Autowired
    CinemaService cinemas;

    @Autowired
    AuditoriumService auditoriums;

    @Autowired
    ShowtimeService showtimes;

    @Autowired
    AccountRepository accountRepo;

    private static final AtomicInteger CLIENT_OCTET = new AtomicInteger(1);

    @Test
    void requestCorrelationHeaderIsGeneratedOrEchoed() throws Exception {
        String generated = mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id"))
                .andReturn().getResponse().getHeader("X-Request-Id");
        assertThat(UUID.fromString(generated)).isNotNull();

        mvc.perform(get("/actuator/health").header("X-Request-Id", "client-trace-abc-123"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "client-trace-abc-123"));

        String overlong = "x".repeat(65);
        String sanitized = mvc.perform(get("/actuator/health").header("X-Request-Id", overlong))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id"))
                .andReturn().getResponse().getHeader("X-Request-Id");
        assertThat(sanitized).isNotEqualTo(overlong);
        assertThat(UUID.fromString(sanitized)).isNotNull();
    }

    @Test
    void prometheusEndpointExposesHttpAndBookingLifecycleMetrics() throws Exception {
        Auditorium hall = auditoriums.create(
                cinemas.create("Obs Cinema " + UUID.randomUUID(), "100 Obs St").id(),
                "Obs Hall",
                2,
                2,
                List.of("B"),
                List.of());
        UUID movieId = movies.create(
                "Obs Movie",
                "Synopsis",
                120,
                "Drama",
                AgeRating.P,
                LocalDate.parse("2026-09-01"),
                "poster").id();
        Instant start = Instant.now().plus(2, ChronoUnit.DAYS);
        UUID showtimeId = showtimes.create(movieId, hall.id(), start, 100_000).id();
        UUID seatId = hall.seats().get(0).id();

        String customer1 = registerAndLoginCustomer();
        String customer2 = registerAndLoginCustomer();

        String bookingBody = mvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + customer1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"showtimeId\":\"%s\",\"seatIds\":[\"%s\"]}".formatted(showtimeId, seatId)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String bookingId = JsonPath.read(bookingBody, "$.id");

        mvc.perform(post("/api/bookings/" + bookingId + "/payment")
                        .header("Authorization", "Bearer " + customer1))
                .andExpect(status().isOk());

        mvc.perform(post("/api/bookings")
                        .header("Authorization", "Bearer " + customer2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"showtimeId\":\"%s\",\"seatIds\":[\"%s\"]}".formatted(showtimeId, seatId)))
                .andExpect(status().isConflict());

        String scrape = mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(scrape)
                .contains("http_server_requests_seconds")
                .contains("cinema_bookings_placed_total")
                .contains("cinema_bookings_seats_booked_total")
                .contains("cinema_bookings_paid_total")
                .contains("cinema_bookings_conflicts_total")
                .contains("reason=\"seats_taken\"");
    }

    @Test
    void actuatorMetricsEndpointRemainsAdminOnly() throws Exception {
        String customer = registerAndLoginCustomer();
        String admin = login("admin@cinema.local", "admin12345");

        mvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/metrics").header("Authorization", "Bearer " + customer))
                .andExpect(status().isForbidden());
        mvc.perform(get("/actuator/metrics").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk());
    }

    private String registerAndLoginCustomer() throws Exception {
        String email = "obs-" + UUID.randomUUID() + "@example.com";
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"password123\",\"fullName\":\"Obs User\"}"
                                .formatted(email)))
                .andExpect(status().isCreated());
        Account registered = accountRepo.findByEmail(email).orElseThrow();
        accountRepo.save(new Account(registered.id(), registered.email(), registered.passwordHash(),
                registered.fullName(), registered.role(), true, null, null));
        return login(email, "password123");
    }

    private String login(String email, String password) throws Exception {
        String ip = "10.70.1." + CLIENT_OCTET.getAndIncrement();
        String response = mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr(ip);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.accessToken");
    }
}
