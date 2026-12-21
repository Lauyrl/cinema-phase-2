package vn.edu.uet.cinema.business.payment;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import vn.edu.uet.cinema.business.ConflictException;
import vn.edu.uet.cinema.business.NotFoundException;
import vn.edu.uet.cinema.business.booking.Booking;
import vn.edu.uet.cinema.business.booking.BookingMetrics;
import vn.edu.uet.cinema.business.booking.BookingRepository;
import vn.edu.uet.cinema.business.booking.BookingStatus;

public class PaymentService {

    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private final BookingRepository bookings;
    private final PaymentRepository payments;
    private final PaymentRefundRepository refunds;
    private final Map<PaymentProvider, PaymentGateway> gateways;
    private final PaymentProvider defaultProvider;
    private final VnPayCallbackVerifier vnPayVerifier;
    private final BookingMetrics bookingMetrics;
    private final PaymentMetrics paymentMetrics;
    private final int maxRefundAttempts;
    private final Duration refundLeaseDuration;

    public PaymentService(
            BookingRepository bookings,
            PaymentRepository payments,
            PaymentRefundRepository refunds,
            Map<PaymentProvider, PaymentGateway> gateways,
            PaymentProvider defaultProvider,
            VnPayCallbackVerifier vnPayVerifier,
            BookingMetrics bookingMetrics,
            PaymentMetrics paymentMetrics,
            int maxRefundAttempts,
            Duration refundLeaseDuration) {
        this.bookings = bookings;
        this.payments = payments;
        this.refunds = refunds;
        this.gateways = gateways.isEmpty() ? Map.of() : new EnumMap<>(gateways);
        this.defaultProvider = defaultProvider == null ? PaymentProvider.MOCK : defaultProvider;
        this.vnPayVerifier = vnPayVerifier;
        this.bookingMetrics = bookingMetrics == null ? BookingMetrics.NOOP : bookingMetrics;
        this.paymentMetrics = paymentMetrics == null ? PaymentMetrics.NOOP : paymentMetrics;
        this.maxRefundAttempts = Math.max(1, maxRefundAttempts);
        this.refundLeaseDuration = refundLeaseDuration == null ? Duration.ofSeconds(60) : refundLeaseDuration;
    }

    public PaymentResult pay(
            UUID customerId,
            UUID bookingId,
            PaymentProvider requestedProvider,
            String rawIdempotencyKey,
            String clientIp,
            String simulationToken,
            Instant now) {
        Booking booking = ownedBooking(customerId, bookingId);
        PaymentProvider provider = requestedProvider != null ? requestedProvider : defaultProvider;
        PaymentGateway gateway = gateways.get(provider);
        if (gateway == null) {
            throw new InvalidPaymentRequestException("Unsupported payment provider: " + provider);
        }

        boolean hasExplicitKey = rawIdempotencyKey != null && !rawIdempotencyKey.isBlank();
        String idempotencyKey;
        UUID paymentId = UUID.randomUUID();
        if (hasExplicitKey) {
            idempotencyKey = normalizeExplicitIdempotencyKey(rawIdempotencyKey);
            Optional<PaymentTransaction> existing = payments.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                return replayIdempotent(existing.get(), booking, now);
            }
        } else {
            List<PaymentTransaction> history = payments.findByBookingId(bookingId);
            Optional<PaymentTransaction> succeeded = history.stream()
                    .filter(tx -> tx.status() == PaymentStatus.SUCCEEDED)
                    .findFirst();
            if (succeeded.isPresent()) {
                return replayIdempotent(succeeded.get(), booking, now);
            }
            Optional<PaymentTransaction> pendingSameProvider = history.stream()
                    .filter(tx -> tx.status() == PaymentStatus.PENDING && tx.provider() == provider)
                    .findFirst();
            if (pendingSameProvider.isPresent()) {
                return replayIdempotent(pendingSameProvider.get(), booking, now);
            }
            idempotencyKey = "auto:" + bookingId + ":" + paymentId;
        }

        BookingStatus status = booking.statusAt(now);
        if (status == BookingStatus.CONFIRMED) {
            return new PaymentResult(booking, payments.findSucceededByBookingId(bookingId).orElse(null));
        }
        if (status != BookingStatus.PENDING) {
            bookingMetrics.recordBookingConflict("hold_expired");
            throw new ConflictException("Booking is " + status + ", only a Pending Booking can be paid");
        }

        String txnRef = paymentId.toString().replace("-", "").toUpperCase(Locale.ROOT);
        PaymentTransaction initial = new PaymentTransaction(
                paymentId,
                bookingId,
                customerId,
                provider,
                idempotencyKey,
                txnRef,
                booking.totalPrice(),
                PaymentStatus.PENDING,
                null,
                null,
                null,
                null,
                now,
                now);

        PaymentTransaction persisted;
        try {
            persisted = payments.save(initial);
        } catch (ConflictException duplicateKey) {
            Optional<PaymentTransaction> concurrent = payments.findByIdempotencyKey(idempotencyKey);
            if (concurrent.isPresent()) {
                return replayIdempotent(concurrent.get(), booking, now);
            }
            throw duplicateKey;
        }
        paymentMetrics.recordPaymentInitiated(provider.name());

        GatewayChargeResult result;
        try {
            result = gateway.charge(new GatewayChargeRequest(
                    persisted.id(),
                    bookingId,
                    persisted.txnRef(),
                    idempotencyKey,
                    booking.totalPrice(),
                    booking.expiresAt(),
                    clientIp,
                    simulationToken));
        } catch (InvalidPaymentRequestException invalid) {
            payments.save(persisted.failed(invalid.getMessage(), now));
            paymentMetrics.recordPaymentFailed(provider.name(), "invalid_request");
            throw invalid;
        } catch (RuntimeException gatewayFailure) {
            String reason = safeMessage(gatewayFailure.getMessage(), "Payment gateway unavailable");
            payments.save(persisted.failed(reason, now));
            paymentMetrics.recordPaymentFailed(provider.name(), "gateway_error");
            throw new PaymentDeclinedException(reason);
        }

        if (result.status() == PaymentStatus.PENDING) {
            PaymentTransaction withUrl = payments.save(persisted.withPaymentUrl(result.paymentUrl(), now));
            return new PaymentResult(booking, withUrl);
        }
        if (result.status() == PaymentStatus.FAILED) {
            String reason = safeMessage(result.failureReason(), "Payment declined by gateway");
            payments.save(persisted.failed(reason, now));
            paymentMetrics.recordPaymentFailed(provider.name(), reason);
            throw new PaymentDeclinedException(reason);
        }

        PaymentTransaction succeededTx = markTransactionSucceeded(persisted, result.providerTransactionNo(),
                result.providerPayDate(), now);
        return confirmAfterSucceededCharge(booking, succeededTx, "late_or_cancelled_payment", now);
    }

    public VnPayIpnResult handleVnPayIpn(Map<String, String> params, Instant now) {
        if (params == null || vnPayVerifier == null || !vnPayVerifier.verifySignature(params)) {
            return new VnPayIpnResult("97", "Invalid Checksum");
        }
        String txnRef = params.get("vnp_TxnRef");
        if (txnRef == null || txnRef.isBlank()) {
            return new VnPayIpnResult("01", "Order not found");
        }
        Optional<PaymentTransaction> found = payments.findByTxnRef(txnRef);
        if (found.isEmpty()) {
            return new VnPayIpnResult("01", "Order not found");
        }
        PaymentTransaction tx = found.get();

        long vnpAmount;
        try {
            vnpAmount = Long.parseLong(params.getOrDefault("vnp_Amount", "-1"));
        } catch (NumberFormatException e) {
            return new VnPayIpnResult("04", "Invalid amount");
        }
        if (vnpAmount != tx.amount() * 100L) {
            return new VnPayIpnResult("04", "Invalid amount");
        }

        if (tx.status() != PaymentStatus.PENDING) {
            return new VnPayIpnResult("02", "Order already confirmed");
        }

        String responseCode = params.get("vnp_ResponseCode");
        String txnStatus = params.get("vnp_TransactionStatus");
        if ("00".equals(responseCode) && (txnStatus == null || "00".equals(txnStatus))) {
            PaymentTransaction succeededTx;
            try {
                succeededTx = payments.save(tx.succeeded(
                        params.get("vnp_TransactionNo"),
                        params.get("vnp_PayDate"),
                        now));
            } catch (ConflictException conflict) {
                Optional<PaymentTransaction> latest = payments.findById(tx.id());
                if (latest.isPresent() && latest.get().status() != PaymentStatus.PENDING) {
                    return new VnPayIpnResult("02", "Order already confirmed");
                }
                PaymentTransaction recorded = payments.save(tx.failed("Duplicate payment for already paid booking", now));
                enqueueCompensatingRefund(recorded, "vnpay_duplicate_payment", now);
                return new VnPayIpnResult("00", "Confirm Success");
            }

            if (bookings.confirm(tx.bookingId(), now)) {
                bookingMetrics.recordBookingPaid();
                paymentMetrics.recordPaymentSucceeded(PaymentProvider.VNPAY.name());
            } else {
                Optional<Booking> current = bookings.findById(tx.bookingId());
                if (current.isEmpty() || current.get().statusAt(now) != BookingStatus.CONFIRMED) {
                    enqueueCompensatingRefund(succeededTx, "vnpay_late_or_cancelled", now);
                }
            }
            return new VnPayIpnResult("00", "Confirm Success");
        }

        String reason = "VNPay declined: responseCode=" + responseCode + ", transactionStatus=" + txnStatus;
        payments.save(tx.failed(reason, now));
        paymentMetrics.recordPaymentFailed(PaymentProvider.VNPAY.name(), responseCode == null ? "unknown" : responseCode);
        return new VnPayIpnResult("00", "Confirm Success");
    }

    public VnPayReturnResult handleVnPayReturn(Map<String, String> params, Instant now) {
        if (params == null || vnPayVerifier == null || !vnPayVerifier.verifySignature(params)) {
            throw new InvalidPaymentRequestException("Invalid VNPay signature");
        }
        String txnRef = params.get("vnp_TxnRef");
        if (txnRef == null || txnRef.isBlank()) {
            throw new InvalidPaymentRequestException("Missing vnp_TxnRef");
        }
        PaymentTransaction tx = payments.findByTxnRef(txnRef)
                .orElseThrow(() -> new NotFoundException("Payment transaction not found"));
        BookingStatus bookingStatus = bookings.findById(tx.bookingId())
                .map(b -> b.statusAt(now))
                .orElse(null);
        String responseCode = params.getOrDefault("vnp_ResponseCode", "");
        String message = "00".equals(responseCode) ? "Payment received" : "Payment was not completed";
        return new VnPayReturnResult(
                tx.txnRef(),
                tx.bookingId(),
                tx.status(),
                bookingStatus,
                responseCode,
                tx.amount(),
                message);
    }

    public BookingPayments getBookingPayments(UUID customerId, UUID bookingId) {
        ownedBooking(customerId, bookingId);
        return new BookingPayments(
                bookingId,
                payments.findByBookingId(bookingId),
                refunds.findByBookingId(bookingId));
    }

    public int processDueRefunds(Instant now, int batchSize) {
        List<PaymentRefund> claimed = refunds.claimDuePending(now, now.plus(refundLeaseDuration), batchSize);
        for (PaymentRefund refund : claimed) {
            processSingleRefund(refund, now);
        }
        return claimed.size();
    }

    private void processSingleRefund(PaymentRefund refund, Instant now) {
        PaymentTransaction tx = payments.findById(refund.paymentTransactionId()).orElse(null);
        PaymentGateway gateway = gateways.get(refund.provider());
        if (tx == null || gateway == null) {
            refunds.save(refund.failed("Missing payment transaction or gateway for provider " + refund.provider(), now));
            paymentMetrics.recordRefundFailed(refund.provider().name());
            return;
        }

        GatewayRefundResult result;
        try {
            result = gateway.refund(new GatewayRefundRequest(
                    refund.id(),
                    refund.bookingId(),
                    tx.txnRef(),
                    refund.idempotencyKey(),
                    refund.amount(),
                    tx.providerTransactionNo(),
                    tx.providerPayDate(),
                    tx.createdAt(),
                    "Cinema booking refund"));
        } catch (RuntimeException e) {
            result = new GatewayRefundResult(false, null, safeMessage(e.getMessage(), "Refund gateway error"));
        }

        Instant finishedAt = Instant.now();
        if (result.succeeded()) {
            refunds.save(refund.succeeded(result.providerRefundRef(), finishedAt));
            paymentMetrics.recordRefundSucceeded(refund.provider().name());
            return;
        }

        String error = safeMessage(result.errorMessage(), "Refund failed");
        if (refund.attempts() >= maxRefundAttempts) {
            refunds.save(refund.failed(error, finishedAt));
            paymentMetrics.recordRefundFailed(refund.provider().name());
            return;
        }

        long backoffSeconds = Math.min(3600L, 30L * (1L << Math.min(10, Math.max(0, refund.attempts() - 1))));
        refunds.save(refund.retryLater(now.plusSeconds(backoffSeconds), error, finishedAt));
    }

    private PaymentResult replayIdempotent(PaymentTransaction existing, Booking booking, Instant now) {
        if (!existing.bookingId().equals(booking.id()) || !existing.customerId().equals(booking.customerId())) {
            throw new ConflictException("Idempotency-Key was already used for another booking");
        }
        if (existing.status() == PaymentStatus.FAILED) {
            throw new PaymentDeclinedException(safeMessage(existing.failureReason(), "Payment declined by gateway"));
        }
        if (existing.status() == PaymentStatus.SUCCEEDED) {
            if (booking.statusAt(now) == BookingStatus.PENDING) {
                return confirmAfterSucceededCharge(booking, existing, "late_or_cancelled_payment", now);
            }
            Booking latestBooking = bookings.findById(booking.id()).orElse(booking);
            return new PaymentResult(latestBooking, existing);
        }

        BookingStatus status = booking.statusAt(now);
        if (status == BookingStatus.PENDING) {
            return new PaymentResult(booking, existing);
        }
        if (status == BookingStatus.CONFIRMED) {
            PaymentTransaction latestTx = payments.findById(existing.id()).orElse(existing);
            return new PaymentResult(booking, latestTx);
        }
        bookingMetrics.recordBookingConflict("hold_expired");
        throw new ConflictException("Booking is " + status + ", only a Pending Booking can be paid");
    }

    private PaymentTransaction markTransactionSucceeded(
            PaymentTransaction tx,
            String providerTransactionNo,
            String providerPayDate,
            Instant now) {
        try {
            return payments.save(tx.succeeded(providerTransactionNo, providerPayDate, now));
        } catch (ConflictException conflict) {
            Optional<PaymentTransaction> alreadySucceeded = payments.findSucceededByBookingId(tx.bookingId());
            if (alreadySucceeded.isPresent()) {
                PaymentTransaction failed = payments.save(tx.failed("Duplicate payment for already paid booking", now));
                enqueueCompensatingRefund(failed, "duplicate_payment", now);
                throw new ConflictException("Booking is already paid");
            }
            throw conflict;
        }
    }

    private PaymentResult confirmAfterSucceededCharge(
            Booking booking,
            PaymentTransaction succeededTx,
            String refundReason,
            Instant now) {
        if (bookings.confirm(booking.id(), now)) {
            bookingMetrics.recordBookingPaid();
            paymentMetrics.recordPaymentSucceeded(succeededTx.provider().name());
            return new PaymentResult(booking.confirmed(), succeededTx);
        }

        Optional<Booking> current = bookings.findById(booking.id());
        if (current.isPresent() && current.get().statusAt(now) == BookingStatus.CONFIRMED) {
            return new PaymentResult(current.get(), succeededTx);
        }

        enqueueCompensatingRefund(succeededTx, refundReason, now);
        throw new ConflictException("Booking could not be confirmed after payment; an automatic refund has been queued");
    }

    private void enqueueCompensatingRefund(PaymentTransaction tx, String reason, Instant now) {
        PaymentRefund refund = new PaymentRefund(
                UUID.randomUUID(),
                tx.bookingId(),
                tx.id(),
                tx.provider(),
                "refund:compensate:" + tx.id(),
                tx.amount(),
                RefundStatus.PENDING,
                0,
                now,
                null,
                null,
                now,
                now);
        refunds.saveIfAbsentByIdempotencyKey(refund);
        paymentMetrics.recordRefundEnqueued(reason);
    }

    private Booking ownedBooking(UUID customerId, UUID bookingId) {
        return bookings.findById(bookingId)
                .filter(booking -> booking.customerId().equals(customerId))
                .orElseThrow(() -> new NotFoundException("Booking not found"));
    }

    private static String normalizeExplicitIdempotencyKey(String rawKey) {
        String trimmed = rawKey.strip();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new InvalidPaymentRequestException(
                    "Idempotency-Key must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return trimmed;
    }

    private static String safeMessage(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
