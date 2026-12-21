package vn.edu.uet.cinema.business.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.account.Account;
import vn.edu.uet.cinema.business.account.InMemoryAccounts;
import vn.edu.uet.cinema.business.account.Role;
import vn.edu.uet.cinema.business.auditorium.Auditorium;
import vn.edu.uet.cinema.business.auditorium.AuditoriumService;
import vn.edu.uet.cinema.business.auditorium.InMemoryAuditoriums;
import vn.edu.uet.cinema.business.auditorium.Seat;
import vn.edu.uet.cinema.business.auditorium.SeatType;
import vn.edu.uet.cinema.business.booking.Booking;
import vn.edu.uet.cinema.business.booking.BookingMetrics;
import vn.edu.uet.cinema.business.booking.BookingService;
import vn.edu.uet.cinema.business.booking.BookingStatus;
import vn.edu.uet.cinema.business.booking.InMemoryBookings;
import vn.edu.uet.cinema.business.booking.InMemorySeatOccupancy;
import vn.edu.uet.cinema.business.cinema.CinemaService;
import vn.edu.uet.cinema.business.cinema.InMemoryCinemas;
import vn.edu.uet.cinema.business.movie.AgeRating;
import vn.edu.uet.cinema.business.movie.InMemoryMovies;
import vn.edu.uet.cinema.business.movie.MovieService;
import vn.edu.uet.cinema.business.showtime.CancellationReason;
import vn.edu.uet.cinema.business.showtime.InMemoryShowtimes;
import vn.edu.uet.cinema.business.showtime.Showtime;
import vn.edu.uet.cinema.business.showtime.ShowtimeService;

class PaymentServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-01T10:00:00Z");

    private final InMemoryAuditoriums auditoriumRows = new InMemoryAuditoriums();
    private final InMemoryShowtimes showtimeRows = new InMemoryShowtimes(auditoriumRows);
    private final InMemoryBookings bookingRows = new InMemoryBookings(showtimeRows);
    private final InMemoryAccounts accounts = new InMemoryAccounts();
    private final CinemaService cinemaService = new CinemaService(new InMemoryCinemas(), auditoriumRows);
    private final MovieService movieService = new MovieService(new InMemoryMovies(), showtimeRows);
    private final AuditoriumService auditoriums = new AuditoriumService(cinemaService, auditoriumRows, showtimeRows);
    private final ShowtimeService showtimes = new ShowtimeService(
            movieService, auditoriums, showtimeRows, new InMemorySeatOccupancy(bookingRows));
    private final BookingService bookingService = new BookingService(showtimes, accounts, bookingRows);

    private final InMemoryPayments paymentRepo = new InMemoryPayments();
    private final InMemoryRefunds refundRepo = new InMemoryRefunds();
    private final StubGateway mockGateway = new StubGateway(PaymentProvider.MOCK);
    private final StubGateway vnPayGateway = new StubGateway(PaymentProvider.VNPAY);
    private final RecordingPaymentMetrics paymentMetrics = new RecordingPaymentMetrics();
    private boolean vnPaySignatureValid = true;

    private final PaymentService service = new PaymentService(
            bookingRows,
            paymentRepo,
            refundRepo,
            Map.of(PaymentProvider.MOCK, mockGateway, PaymentProvider.VNPAY, vnPayGateway),
            PaymentProvider.MOCK,
            params -> vnPaySignatureValid,
            BookingMetrics.NOOP,
            paymentMetrics,
            3,
            Duration.ofSeconds(60));

    private final UUID customerId = verifiedCustomer();
    private final Showtime showtime = createShowtime();
    private final Seat seat = auditorium().seats().get(0);

    @Test
    void mockPaymentConfirmsBookingAndRecordsSucceededTransaction() {
        Booking pending = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);

        PaymentResult result = service.pay(customerId, pending.id(), PaymentProvider.MOCK, "key-1", "127.0.0.1", null, NOW);

        assertThat(result.booking().status()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(result.transaction().status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(result.transaction().amount()).isEqualTo(100_000L);
        assertThat(paymentMetrics.succeeded).isEqualTo(1);
    }

    @Test
    void declinedMockPaymentLeavesBookingPendingAndAllowsRetryWithNewIdempotencyKey() {
        Booking pending = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);

        assertThatThrownBy(() -> service.pay(customerId, pending.id(), PaymentProvider.MOCK, "k-fail", "127.0.0.1",
                "DECLINED", NOW))
                .isInstanceOf(PaymentDeclinedException.class)
                .hasMessageContaining("declined");

        assertThat(bookingService.get(customerId, pending.id()).status()).isEqualTo(BookingStatus.PENDING);

        // Retrying with the exact same Idempotency-Key deterministically replays the declined error without re-charging.
        assertThatThrownBy(() -> service.pay(customerId, pending.id(), PaymentProvider.MOCK, "k-fail", "127.0.0.1",
                null, NOW))
                .isInstanceOf(PaymentDeclinedException.class);
        assertThat(mockGateway.chargeCalls.get()).isEqualTo(1);

        // Retrying with a new Idempotency-Key succeeds.
        PaymentResult retried = service.pay(customerId, pending.id(), PaymentProvider.MOCK, "k-ok", "127.0.0.1",
                null, NOW);
        assertThat(retried.booking().status()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(mockGateway.chargeCalls.get()).isEqualTo(2);
    }

    @Test
    void paymentWithoutExplicitIdempotencyKeyCanRetryAfterFailureAndReplaysSuccessOrPending() {
        Booking mockBooking = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);

        assertThatThrownBy(() -> service.pay(customerId, mockBooking.id(), PaymentProvider.MOCK, null, "127.0.0.1",
                "DECLINED", NOW))
                .isInstanceOf(PaymentDeclinedException.class);
        assertThat(mockGateway.chargeCalls.get()).isEqualTo(1);

        // Retry without Idempotency-Key succeeds
        PaymentResult paid = service.pay(customerId, mockBooking.id(), PaymentProvider.MOCK, null, "127.0.0.1",
                null, NOW);
        assertThat(paid.booking().status()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(mockGateway.chargeCalls.get()).isEqualTo(2);

        // Calling again without Idempotency-Key replays the succeeded transaction
        PaymentResult replayed = service.pay(customerId, mockBooking.id(), PaymentProvider.MOCK, null, "127.0.0.1",
                null, NOW);
        assertThat(replayed.transaction().id()).isEqualTo(paid.transaction().id());
        assertThat(mockGateway.chargeCalls.get()).isEqualTo(2);

        // Calling VNPAY twice without Idempotency-Key while PENDING reuses the existing transaction
        UUID otherCustomer = verifiedCustomer();
        Booking vnPayBooking = bookingService.book(otherCustomer, showtime.id(),
                List.of(auditorium().seats().get(1).id()), NOW);
        PaymentResult firstVnPay = service.pay(otherCustomer, vnPayBooking.id(), PaymentProvider.VNPAY, null,
                "127.0.0.1", null, NOW);
        PaymentResult secondVnPay = service.pay(otherCustomer, vnPayBooking.id(), PaymentProvider.VNPAY, "  ",
                "127.0.0.1", null, NOW);
        assertThat(secondVnPay.transaction().id()).isEqualTo(firstVnPay.transaction().id());
        assertThat(vnPayGateway.chargeCalls.get()).isEqualTo(1);
    }

    @Test
    void reusingIdempotencyKeyForDifferentBookingIsConflict() {
        Booking first = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);
        service.pay(customerId, first.id(), PaymentProvider.MOCK, "shared-key", "127.0.0.1", null, NOW);

        UUID otherCustomer = verifiedCustomer();
        Booking second = bookingService.book(otherCustomer, showtime.id(),
                List.of(auditorium().seats().get(1).id()), NOW);

        assertThatThrownBy(() -> service.pay(otherCustomer, second.id(), PaymentProvider.MOCK, "shared-key",
                "127.0.0.1", null, NOW))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void syncChargeThatCannotConfirmQueuesAutomaticCompensatingRefund() {
        Booking pending = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);
        // Simulate hold expiring right when gateway confirms charge
        Instant afterExpiry = NOW.plus(Duration.ofMinutes(11));

        // Charge succeeds on gateway via a wrapper that sees booking as expired during confirm
        StubGateway slowGateway = new StubGateway(PaymentProvider.MOCK) {
            @Override
            public GatewayChargeResult charge(GatewayChargeRequest request) {
                // Cancel the showtime mid-flight so confirm() returns false
                showtimes.cancel(showtime.id(), CancellationReason.POWER_OUTAGE, null, NOW.plusSeconds(1));
                return super.charge(request);
            }
        };
        PaymentService raceService = new PaymentService(
                bookingRows,
                paymentRepo,
                refundRepo,
                Map.of(PaymentProvider.MOCK, slowGateway),
                PaymentProvider.MOCK,
                params -> true,
                BookingMetrics.NOOP,
                paymentMetrics,
                3,
                Duration.ofSeconds(60));

        assertThatThrownBy(() -> raceService.pay(customerId, pending.id(), PaymentProvider.MOCK, "race-key",
                "127.0.0.1", null, NOW.plusSeconds(2)))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("automatic refund");

        List<PaymentRefund> queued = refundRepo.findByBookingId(pending.id());
        assertThat(queued).hasSize(1);
        assertThat(queued.getFirst().status()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentMetrics.refundsEnqueued).isEqualTo(1);
    }

    @Test
    void vnPayAsyncFlowAndIpnValidationRules() {
        Booking pending = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);

        PaymentResult initiated = service.pay(customerId, pending.id(), PaymentProvider.VNPAY, "vnp-1",
                "127.0.0.1", null, NOW);
        assertThat(initiated.booking().status()).isEqualTo(BookingStatus.PENDING);
        assertThat(initiated.transaction().status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(initiated.transaction().paymentUrl()).contains("https://sandbox.vnpayment.vn");

        // Replaying with the same key returns the existing PENDING transaction and URL without calling gateway again.
        PaymentResult replayed = service.pay(customerId, pending.id(), PaymentProvider.VNPAY, "vnp-1",
                "127.0.0.1", null, NOW);
        assertThat(replayed.transaction().id()).isEqualTo(initiated.transaction().id());
        assertThat(vnPayGateway.chargeCalls.get()).isEqualTo(1);

        String txnRef = initiated.transaction().txnRef();

        // 1. Invalid checksum -> 97
        vnPaySignatureValid = false;
        assertThat(service.handleVnPayIpn(Map.of("vnp_TxnRef", txnRef), NOW).rspCode()).isEqualTo("97");
        vnPaySignatureValid = true;

        // 2. Unknown txnRef -> 01
        assertThat(service.handleVnPayIpn(Map.of("vnp_TxnRef", "UNKNOWN", "vnp_Amount", "10000000"), NOW).rspCode())
                .isEqualTo("01");

        // 3. Invalid amount -> 04
        assertThat(service.handleVnPayIpn(Map.of("vnp_TxnRef", txnRef, "vnp_Amount", "99900"), NOW).rspCode())
                .isEqualTo("04");

        // 4. Valid IPN -> 00 and confirms booking
        VnPayIpnResult ok = service.handleVnPayIpn(Map.of(
                "vnp_TxnRef", txnRef,
                "vnp_Amount", "10000000",
                "vnp_ResponseCode", "00",
                "vnp_TransactionStatus", "00",
                "vnp_TransactionNo", "14422110",
                "vnp_PayDate", "20261001170000"), NOW.plusSeconds(10));
        assertThat(ok.rspCode()).isEqualTo("00");
        assertThat(bookingService.get(customerId, pending.id()).status()).isEqualTo(BookingStatus.CONFIRMED);
        PaymentTransaction updatedTx = paymentRepo.findByTxnRef(txnRef).orElseThrow();
        assertThat(updatedTx.providerTransactionNo()).isEqualTo("14422110");
        assertThat(updatedTx.providerPayDate()).isEqualTo("20261001170000");

        // 5. Duplicate IPN -> 02
        assertThat(service.handleVnPayIpn(Map.of(
                "vnp_TxnRef", txnRef,
                "vnp_Amount", "10000000",
                "vnp_ResponseCode", "00"), NOW.plusSeconds(20)).rspCode()).isEqualTo("02");
    }

    @Test
    void lateVnPayIpnAfterHoldExpiredEnqueuesCompensatingRefund() {
        Booking pending = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);
        PaymentResult initiated = service.pay(customerId, pending.id(), PaymentProvider.VNPAY, "vnp-late",
                "127.0.0.1", null, NOW);

        VnPayIpnResult ipn = service.handleVnPayIpn(Map.of(
                "vnp_TxnRef", initiated.transaction().txnRef(),
                "vnp_Amount", "10000000",
                "vnp_ResponseCode", "00",
                "vnp_TransactionStatus", "00",
                "vnp_TransactionNo", "14499999",
                "vnp_PayDate", "20261001171500"), NOW.plus(Duration.ofMinutes(15)));

        assertThat(ipn.rspCode()).isEqualTo("00");
        assertThat(refundRepo.findByBookingId(pending.id())).hasSize(1);
    }

    @Test
    void refundOutboxRetriesWithBackoffAndMarksFailedAfterMaxAttempts() {
        Booking pending = bookingService.book(customerId, showtime.id(), List.of(seat.id()), NOW);
        PaymentResult paid = service.pay(customerId, pending.id(), PaymentProvider.MOCK, "pay-rf", "127.0.0.1",
                null, NOW);
        PaymentRefund refund = refundRepo.saveIfAbsentByIdempotencyKey(new PaymentRefund(
                UUID.randomUUID(), pending.id(), paid.transaction().id(), PaymentProvider.MOCK,
                "refund:test:" + pending.id(), 100_000L, RefundStatus.PENDING, 0, NOW, null, null, NOW, NOW));

        mockGateway.failRefunds = true;
        // Attempt 1 -> retry in 30s
        service.processDueRefunds(NOW, 10);
        PaymentRefund after1 = refundRepo.findByBookingId(pending.id()).getFirst();
        assertThat(after1.status()).isEqualTo(RefundStatus.PENDING);
        assertThat(after1.attempts()).isEqualTo(1);
        assertThat(after1.nextRetryAt()).isEqualTo(NOW.plusSeconds(30));

        // Attempt 2 -> retry in 60s
        service.processDueRefunds(NOW.plusSeconds(31), 10);
        PaymentRefund after2 = refundRepo.findByBookingId(pending.id()).getFirst();
        assertThat(after2.status()).isEqualTo(RefundStatus.PENDING);
        assertThat(after2.attempts()).isEqualTo(2);

        // Attempt 3 (maxAttempts=3) -> permanent FAILED
        service.processDueRefunds(NOW.plusSeconds(120), 10);
        PaymentRefund after3 = refundRepo.findByBookingId(pending.id()).getFirst();
        assertThat(after3.status()).isEqualTo(RefundStatus.FAILED);
        assertThat(after3.attempts()).isEqualTo(3);
        assertThat(paymentMetrics.refundsFailed).isEqualTo(1);

        // Separate refund succeeds when gateway recovers
        mockGateway.failRefunds = false;
        refundRepo.saveIfAbsentByIdempotencyKey(new PaymentRefund(
                UUID.randomUUID(), pending.id(), paid.transaction().id(), PaymentProvider.MOCK,
                "refund:test:ok", 100_000L, RefundStatus.PENDING, 0, NOW, null, null, NOW, NOW));
        service.processDueRefunds(NOW.plusSeconds(200), 10);
        assertThat(paymentMetrics.refundsSucceeded).isEqualTo(1);
    }

    private UUID verifiedCustomer() {
        UUID id = UUID.randomUUID();
        accounts.save(new Account(id, "pay-" + id + "@example.com", "hash", "Customer", Role.CUSTOMER, true, null, null));
        return id;
    }

    private Auditorium hall;

    private Auditorium auditorium() {
        if (hall == null) {
            UUID cinemaId = cinemaService.create("Cinema", "Address").id();
            hall = auditoriums.create(cinemaId, "Hall", 1, 2, List.of(), List.of());
        }
        return hall;
    }

    private Showtime createShowtime() {
        Auditorium h = auditorium();
        UUID movieId = movieService.create("Film", "Desc", 90, "Drama", AgeRating.P,
                java.time.LocalDate.of(2026, 10, 1), "poster").id();
        return showtimes.create(movieId, h.id(), NOW.plus(Duration.ofHours(2)), 100_000);
    }

    private static class StubGateway implements PaymentGateway {

        private final PaymentProvider provider;
        final AtomicInteger chargeCalls = new AtomicInteger();
        boolean failRefunds = false;

        StubGateway(PaymentProvider provider) {
            this.provider = provider;
        }

        @Override
        public PaymentProvider provider() {
            return provider;
        }

        @Override
        public GatewayChargeResult charge(GatewayChargeRequest request) {
            chargeCalls.incrementAndGet();
            if ("DECLINED".equalsIgnoreCase(request.simulationToken())) {
                return new GatewayChargeResult(PaymentStatus.FAILED, null, null, null, "Card was declined by issuer");
            }
            if (provider == PaymentProvider.VNPAY) {
                return new GatewayChargeResult(PaymentStatus.PENDING,
                        "https://sandbox.vnpayment.vn/paymentv2/vpcpay.html?vnp_TxnRef=" + request.txnRef(),
                        null, null, null);
            }
            return new GatewayChargeResult(PaymentStatus.SUCCEEDED, null, "MOCK-TX-" + request.txnRef(),
                    "20261001170000", null);
        }

        @Override
        public GatewayRefundResult refund(GatewayRefundRequest request) {
            if (failRefunds) {
                return new GatewayRefundResult(false, null, "Gateway timeout");
            }
            return new GatewayRefundResult(true, "RF-" + request.refundId(), null);
        }
    }

    private static final class InMemoryPayments implements PaymentRepository {

        private final Map<UUID, PaymentTransaction> rows = new HashMap<>();

        @Override
        public PaymentTransaction save(PaymentTransaction transaction) {
            Optional<PaymentTransaction> dupKey = findByIdempotencyKey(transaction.idempotencyKey());
            if (dupKey.isPresent() && !dupKey.get().id().equals(transaction.id())) {
                throw new ConflictException("Duplicate idempotency key");
            }
            rows.put(transaction.id(), transaction);
            return transaction;
        }

        @Override
        public Optional<PaymentTransaction> findById(UUID id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public Optional<PaymentTransaction> findByIdempotencyKey(String idempotencyKey) {
            return rows.values().stream().filter(t -> t.idempotencyKey().equals(idempotencyKey)).findFirst();
        }

        @Override
        public Optional<PaymentTransaction> findByTxnRef(String txnRef) {
            return rows.values().stream().filter(t -> t.txnRef().equals(txnRef)).findFirst();
        }

        @Override
        public Optional<PaymentTransaction> findSucceededByBookingId(UUID bookingId) {
            return rows.values().stream()
                    .filter(t -> t.bookingId().equals(bookingId) && t.status() == PaymentStatus.SUCCEEDED)
                    .findFirst();
        }

        @Override
        public List<PaymentTransaction> findByBookingId(UUID bookingId) {
            return rows.values().stream()
                    .filter(t -> t.bookingId().equals(bookingId))
                    .sorted(Comparator.comparing(PaymentTransaction::createdAt).reversed())
                    .toList();
        }
    }

    private static final class InMemoryRefunds implements PaymentRefundRepository {

        private final Map<UUID, PaymentRefund> rows = new HashMap<>();

        @Override
        public PaymentRefund save(PaymentRefund refund) {
            rows.put(refund.id(), refund);
            return refund;
        }

        @Override
        public PaymentRefund saveIfAbsentByIdempotencyKey(PaymentRefund refund) {
            return rows.values().stream()
                    .filter(r -> r.idempotencyKey().equals(refund.idempotencyKey()))
                    .findFirst()
                    .orElseGet(() -> save(refund));
        }

        @Override
        public List<PaymentRefund> findByBookingId(UUID bookingId) {
            return rows.values().stream()
                    .filter(r -> r.bookingId().equals(bookingId))
                    .sorted(Comparator.comparing(PaymentRefund::createdAt).reversed())
                    .toList();
        }

        @Override
        public List<PaymentRefund> claimDuePending(Instant now, Instant leaseUntil, int batchSize) {
            List<PaymentRefund> due = new ArrayList<>();
            for (PaymentRefund refund : rows.values()) {
                if (refund.status() == RefundStatus.PENDING && !refund.nextRetryAt().isAfter(now)) {
                    PaymentRefund claimed = new PaymentRefund(
                            refund.id(), refund.bookingId(), refund.paymentTransactionId(), refund.provider(),
                            refund.idempotencyKey(), refund.amount(), refund.status(), refund.attempts() + 1,
                            leaseUntil, refund.providerRefundRef(), refund.lastError(), refund.createdAt(), now);
                    rows.put(claimed.id(), claimed);
                    due.add(claimed);
                    if (due.size() >= batchSize) {
                        break;
                    }
                }
            }
            return due;
        }
    }

    private static final class RecordingPaymentMetrics implements PaymentMetrics {

        int initiated;
        int succeeded;
        int failed;
        int refundsEnqueued;
        int refundsSucceeded;
        int refundsFailed;

        @Override
        public void recordPaymentInitiated(String provider) {
            initiated++;
        }

        @Override
        public void recordPaymentSucceeded(String provider) {
            succeeded++;
        }

        @Override
        public void recordPaymentFailed(String provider, String reason) {
            failed++;
        }

        @Override
        public void recordRefundEnqueued(String reason) {
            refundsEnqueued++;
        }

        @Override
        public void recordRefundSucceeded(String provider) {
            refundsSucceeded++;
        }

        @Override
        public void recordRefundFailed(String provider) {
            refundsFailed++;
        }
    }
}
