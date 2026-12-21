package vn.edu.uet.cinema.api.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import vn.edu.uet.cinema.TestcontainersConfiguration;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.AccountRepository;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.AuditoriumService;
import vn.edu.uet.cinema.business.cinema.CinemaService;
import vn.edu.uet.cinema.business.movie.AgeRating;
import vn.edu.uet.cinema.business.movie.MovieService;
import vn.edu.uet.cinema.business.payment.PaymentRefund;
import vn.edu.uet.cinema.business.payment.PaymentRefundRepository;
import vn.edu.uet.cinema.business.payment.PaymentService;
import vn.edu.uet.cinema.business.showtime.CancellationReason;
import vn.edu.uet.cinema.business.showtime.ShowtimeService;
import vn.edu.uet.cinema.config.payment.VnPaySigner;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PaymentApiTest {

    @Autowired MockMvc rawMvc;
    @Autowired MovieService movies;
    @Autowired CinemaService cinemas;
    @Autowired AuditoriumService auditoriums;
    @Autowired ShowtimeService showtimes;
    @Autowired AccountRepository accountRepo;
    @Autowired PaymentService paymentService;
    @Autowired PaymentRefundRepository refundRepo;
    @Autowired VnPaySigner vnPaySigner;

    private static final AtomicInteger CLIENT_OCTET = new AtomicInteger(1);

    @Test
    void mockPaymentSupportsIdempotencyDeclineSimulationAndRetry() throws Exception {
        Auditorium hall = auditorium();
        UUID showtimeId = showtime(hall);
        String token = customer();
        String bookingId = hold(token, showtimeId, hall.seats().get(0).id());

        // 1. Declined simulation returns 402 Problem Details and keeps booking PENDING.
        perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "attempt-declined-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"MOCK\",\"simulationToken\":\"DECLINED\"}"))
                .andExpect(status().isPaymentRequired())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(402))
                .andExpect(jsonPath("$.detail").value(containsString("declined")));

        // 2. Retrying with the same Idempotency-Key replays 402 deterministically.
        perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "attempt-declined-1"))
                .andExpect(status().isPaymentRequired());

        // 3. Retrying with a fresh Idempotency-Key succeeds and confirms booking.
        String paidJson = perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "attempt-ok-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.payment.provider").value("MOCK"))
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"))
                .andReturn().getResponse().getContentAsString();
        String txId = JsonPath.read(paidJson, "$.payment.id");

        // 4. Replaying succeeded Idempotency-Key returns same transaction id.
        perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "attempt-ok-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment.id").value(txId));

        // 5. Reusing same Idempotency-Key on a different booking returns 409 Conflict.
        String otherToken = customer();
        String otherBooking = hold(otherToken, showtimeId, hall.seats().get(1).id());
        perform(post("/api/bookings/" + otherBooking + "/payment")
                .header("Authorization", "Bearer " + otherToken)
                .header("Idempotency-Key", "attempt-ok-2"))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void paymentWithoutIdempotencyKeyRetriesAfterDeclineAndReplaysSuccess() throws Exception {
        Auditorium hall = auditorium();
        UUID showtimeId = showtime(hall);
        String token = customer();
        String bookingId = hold(token, showtimeId, hall.seats().get(0).id());

        perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"MOCK\",\"simulationToken\":\"DECLINED\"}"))
                .andExpect(status().isPaymentRequired());

        String paidJson = perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"MOCK\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"))
                .andReturn().getResponse().getContentAsString();
        String txId = JsonPath.read(paidJson, "$.payment.id");

        perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment.id").value(txId));
    }

    @Test
    void vnPayCheckoutIpnAndReturnFlowWorksEndToEnd() throws Exception {
        Auditorium hall = auditorium();
        UUID showtimeId = showtime(hall);
        String token = customer();
        String bookingId = hold(token, showtimeId, hall.seats().get(0).id());

        String initResponse = perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "vnpay-init-" + bookingId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"VNPAY\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.payment.provider").value("VNPAY"))
                .andExpect(jsonPath("$.payment.status").value("PENDING"))
                .andExpect(jsonPath("$.payment.paymentUrl").value(containsString("sandbox.vnpayment.vn")))
                .andReturn().getResponse().getContentAsString();

        String txnRef = JsonPath.read(initResponse, "$.payment.txnRef");
        long amount = ((Number) JsonPath.read(initResponse, "$.payment.amount")).longValue();

        // Build signed VNPay callback params
        Map<String, String> vnpParams = new LinkedHashMap<>();
        vnpParams.put("vnp_TmnCode", "TESTTMN01");
        vnpParams.put("vnp_Amount", String.valueOf(amount * 100L));
        vnpParams.put("vnp_TxnRef", txnRef);
        vnpParams.put("vnp_ResponseCode", "00");
        vnpParams.put("vnp_TransactionStatus", "00");
        vnpParams.put("vnp_TransactionNo", "14555001");
        vnpParams.put("vnp_PayDate", "20261218160000");
        vnpParams.put("vnp_OrderInfo", "Thanh toan dat ve " + bookingId);
        String secureHash = vnPaySigner.signParams(vnpParams);
        vnpParams.put("vnp_SecureHash", secureHash);

        // Tampered signature must return RspCode 97
        Map<String, String> tamperedParams = new LinkedHashMap<>(vnpParams);
        tamperedParams.put("vnp_SecureHash", "tampered");
        perform(applyParams(get("/api/payments/vnpay/ipn"), tamperedParams))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.RspCode").value("97"));

        // Valid IPN confirms booking and returns RspCode 00
        perform(applyParams(get("/api/payments/vnpay/ipn"), vnpParams))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.RspCode").value("00"))
                .andExpect(jsonPath("$.Message").value("Confirm Success"));

        perform(get("/api/bookings/" + bookingId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        // Duplicate IPN returns RspCode 02
        perform(applyParams(get("/api/payments/vnpay/ipn"), vnpParams))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.RspCode").value("02"));

        // Return URL validates signature and shows CONFIRMED booking
        perform(applyParams(get("/api/payments/vnpay/return"), vnpParams))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.txnRef").value(txnRef))
                .andExpect(jsonPath("$.paymentStatus").value("SUCCEEDED"))
                .andExpect(jsonPath("$.bookingStatus").value("CONFIRMED"));

        // Tampered return URL is rejected with 400
        Map<String, String> badReturnParams = new LinkedHashMap<>(vnpParams);
        badReturnParams.put("vnp_SecureHash", "bad-hash");
        perform(applyParams(get("/api/payments/vnpay/return"), badReturnParams))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void cancellingShowtimeEnqueuesRefundOutboxAndProcessesIdempotently() throws Exception {
        Auditorium hall = auditorium();
        UUID showtimeId = showtime(hall);
        String token = customer();
        String bookingId = hold(token, showtimeId, hall.seats().get(0).id());

        perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        showtimes.cancel(showtimeId, CancellationReason.EQUIPMENT_FAILURE, "Projector down", Instant.now());

        // Refund outbox row was atomically enqueued during cancellation
        List<PaymentRefund> queued = refundRepo.findByBookingId(UUID.fromString(bookingId));
        assertThat(queued).hasSize(1);
        assertThat(queued.getFirst().status().name()).isEqualTo("PENDING");

        int processed = paymentService.processDueRefunds(Instant.now(), 10);
        assertThat(processed).isGreaterThanOrEqualTo(1);

        perform(get("/api/bookings/" + bookingId + "/payments").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payments[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refunds[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refunds[0].providerRefundRef").value(containsString("MOCK-RF-")));
    }

    @Test
    void concurrentOutboxClaimWithSkipLockedNeverClaimsSameRefundTwice() throws Exception {
        Auditorium hall = auditorium();
        UUID showtimeId = showtime(hall);
        String token = customer();
        String bookingId = hold(token, showtimeId, hall.seats().get(0).id());

        perform(post("/api/bookings/" + bookingId + "/payment")
                .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        showtimes.cancel(showtimeId, CancellationReason.EMERGENCY, null, Instant.now());

        Instant claimNow = Instant.now();
        Instant leaseUntil = claimNow.plusSeconds(60);
        CountDownLatch start = new CountDownLatch(1);
        Callable<List<PaymentRefund>> claimTask = () -> {
            start.await();
            return refundRepo.claimDuePending(claimNow, leaseUntil, 10);
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<PaymentRefund>> f1 = pool.submit(claimTask);
            Future<List<PaymentRefund>> f2 = pool.submit(claimTask);
            start.countDown();
            List<UUID> claimed1 = f1.get().stream().map(PaymentRefund::id).toList();
            List<UUID> claimed2 = f2.get().stream().map(PaymentRefund::id).toList();
            UUID targetRefundId = refundRepo.findByBookingId(UUID.fromString(bookingId)).getFirst().id();

            long timesClaimed = (claimed1.contains(targetRefundId) ? 1 : 0)
                    + (claimed2.contains(targetRefundId) ? 1 : 0);
            assertThat(timesClaimed).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private MockHttpServletRequestBuilder applyParams(MockHttpServletRequestBuilder builder, Map<String, String> params) {
        for (Map.Entry<String, String> entry : params.entrySet()) {
            builder = builder.param(entry.getKey(), entry.getValue());
        }
        return builder;
    }

    private Auditorium auditorium() {
        UUID cinemaId = cinemas.create("Cinema " + UUID.randomUUID(), "1 Example Street").id();
        return auditoriums.create(cinemaId, "Hall 1", 2, 2, List.of(), List.of());
    }

    private UUID showtime(Auditorium hall) {
        UUID movieId = movies.create("Movie", "Synopsis", 90, "Drama", AgeRating.P, LocalDate.parse("2026-10-01"),
                "https://example.com/poster.jpg").id();
        return showtimes.create(movieId, hall.id(), Instant.now().plus(1, ChronoUnit.DAYS), 100_000).id();
    }

    private String hold(String token, UUID showtimeId, UUID seatId) throws Exception {
        String body = perform(post("/api/bookings").with(clientIp())
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"showtimeId\":\"%s\",\"seatIds\":[\"%s\"]}".formatted(showtimeId, seatId)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private String customer() throws Exception {
        String email = "payment-" + UUID.randomUUID() + "@example.com";
        perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"password123\",\"fullName\":\"Customer\"}".formatted(email)))
                .andExpect(status().isCreated());
        Account registered = accountRepo.findByEmail(email).orElseThrow();
        accountRepo.save(new Account(registered.id(), registered.email(), registered.passwordHash(),
                registered.fullName(), registered.role(), true, null, null));
        String body = perform(post("/api/auth/login").with(clientIp())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"password123\"}".formatted(email)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    private ResultActions perform(MockHttpServletRequestBuilder request) throws Exception {
        return rawMvc.perform(request.with(req -> {
            if ("127.0.0.1".equals(req.getRemoteAddr())) {
                req.setRemoteAddr("10.20.0.1");
            }
            return req;
        }));
    }

    private static RequestPostProcessor clientIp() {
        String ip = "10.20." + (CLIENT_OCTET.getAndIncrement() / 250 + 1) + "." + (CLIENT_OCTET.get() % 250 + 1);
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }
}
