package vn.edu.uet.cinema.api.booking;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.uet.cinema.api.PageResponse;
import vn.edu.uet.cinema.business.booking.BookedSeat;
import vn.edu.uet.cinema.business.booking.Booking;
import vn.edu.uet.cinema.business.booking.BookingService;
import vn.edu.uet.cinema.business.booking.BookingStatus;
import vn.edu.uet.cinema.business.payment.BookingPayments;
import vn.edu.uet.cinema.business.payment.PaymentProvider;
import vn.edu.uet.cinema.business.payment.PaymentRefund;
import vn.edu.uet.cinema.business.payment.PaymentResult;
import vn.edu.uet.cinema.business.payment.PaymentService;
import vn.edu.uet.cinema.business.payment.PaymentStatus;
import vn.edu.uet.cinema.business.payment.PaymentTransaction;
import vn.edu.uet.cinema.business.payment.RefundStatus;
import vn.edu.uet.cinema.config.OpenApiConfig;

@RestController
@Tag(name = "Bookings", description = "Customer-owned seat holds, payment, and booking retrieval.")
class BookingController {

        private final BookingService bookings;
        private final PaymentService payments;

        BookingController(BookingService bookings, PaymentService payments) {
                this.bookings = bookings;
                this.payments = payments;
        }

	@PostMapping("/api/bookings")
	@Operation(summary = "Book seats", description = "Creates a 10-minute Pending hold for 1–8 unique seats in a future, "
		+ "non-cancelled showtime. Customers must have a verified email and can have at most one live Pending booking; "
		+ "an unverified email, taken seats, cancelled/started showtimes, or an existing hold cause 409. Duplicate IDs "
		+ "or seats outside its auditorium are 400; an unknown showtime is 404. Requires CUSTOMER.")
	@ResponseStatus(HttpStatus.CREATED)
	@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
	BookingResponse book(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody BookingRequest request) {
		Instant now = Instant.now();
		return BookingResponse.from(bookings.book(customerId(jwt), request.showtimeId(), request.seatIds(), now), now);
	}

        @GetMapping("/api/bookings")
        @Operation(summary = "List my bookings", description = "Returns a paginated list of the authenticated customer's bookings, newest first. "
                + "Requires CUSTOMER.")
        @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
        PageResponse<BookingResponse> list(
                @AuthenticationPrincipal Jwt jwt,
                @Parameter(description = "1-based page number (defaults to 1).", example = "1")
                @RequestParam(defaultValue = "1") int page,
                @Parameter(description = "Page size (defaults to 20, max 100).", example = "20")
                @RequestParam(defaultValue = "20") int size) {
                Instant now = Instant.now();
                return PageResponse.from(bookings.list(customerId(jwt), page, size).map(booking -> BookingResponse.from(booking, now)));
        }

        @GetMapping("/api/bookings/{id}")
        @Operation(summary = "Get my booking", description = "Returns a booking owned by the authenticated customer. Another "
                + "customer's booking is indistinguishable from a missing booking and returns 404. Requires CUSTOMER.")
        @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
        BookingResponse get(@AuthenticationPrincipal Jwt jwt,
                @Parameter(description = "Booking UUID owned by the authenticated customer.",
                        example = "550e8400-e29b-41d4-a716-446655440030") @PathVariable UUID id) {
                return BookingResponse.from(bookings.get(customerId(jwt), id), Instant.now());
        }

        @PostMapping("/api/bookings/{id}/payment")
        @Operation(summary = "Pay for my booking", description = "Initiates or confirms payment for a live Pending booking via "
                + "the selected payment provider (MOCK synchronous or VNPAY Sandbox). Supports Idempotency-Key for safe retries; "
                + "async providers such as VNPAY return HTTP 202 with paymentUrl. Declined payments return 402; expired holds "
                + "return 409; missing or another customer's booking returns 404. Requires CUSTOMER.")
        @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
        ResponseEntity<PaymentBookingResponse> pay(@AuthenticationPrincipal Jwt jwt,
                @Parameter(description = "Booking UUID owned by the authenticated customer.",
                        example = "550e8400-e29b-41d4-a716-446655440030") @PathVariable UUID id,
                @Parameter(description = "Optional idempotency key for safely retrying a payment request.",
                        example = "pay-550e8400-attempt-1")
                @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                @RequestBody(required = false) PaymentRequest request,
                HttpServletRequest httpRequest) {
                Instant now = Instant.now();
                PaymentProvider provider = request == null ? null : request.provider();
                String simulationToken = request == null ? null : request.simulationToken();
                PaymentResult result = payments.pay(customerId(jwt), id, provider, idempotencyKey,
                        httpRequest.getRemoteAddr(), simulationToken, now);
                HttpStatus status = result.transaction() != null
                        && result.transaction().status() == PaymentStatus.PENDING
                        ? HttpStatus.ACCEPTED
                        : HttpStatus.OK;
                return ResponseEntity.status(status).body(PaymentBookingResponse.from(result, now));
        }

        @GetMapping("/api/bookings/{id}/payments")
        @Operation(summary = "List payments and refunds for my booking",
                description = "Returns all payment transactions and refund outbox entries for a booking owned by the "
                        + "authenticated customer. Requires CUSTOMER.")
        @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
        BookingPaymentsResponse listPayments(@AuthenticationPrincipal Jwt jwt,
                @Parameter(description = "Booking UUID owned by the authenticated customer.",
                        example = "550e8400-e29b-41d4-a716-446655440030") @PathVariable UUID id) {
                return BookingPaymentsResponse.from(payments.getBookingPayments(customerId(jwt), id));
        }

        @DeleteMapping("/api/bookings/{id}")
        @Operation(summary = "Abandon my pending booking", description = "Deletes a Pending booking and releases its seats. "
                + "Expired holds can be abandoned too. Confirmed or Refunded bookings cannot be cancelled by a customer and return 409. "
                + "Missing or another customer's "
                + "booking returns 404. Requires CUSTOMER.")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
        void abandon(@AuthenticationPrincipal Jwt jwt,
                @Parameter(description = "Booking UUID owned by the authenticated customer.",
                        example = "550e8400-e29b-41d4-a716-446655440030") @PathVariable UUID id) {
                bookings.abandon(customerId(jwt), id);
        }

        private static UUID customerId(Jwt jwt) {
                return UUID.fromString(jwt.getSubject());
        }

        record BookingRequest(@NotNull(message = "Showtime is required")
                @Schema(description = "Showtime to book.", example = "550e8400-e29b-41d4-a716-446655440010") UUID showtimeId,
                @NotNull(message = "Seats are required")
                @ArraySchema(arraySchema = @Schema(description = "Choose 1–8 unique seat IDs for this showtime.",
                        example = "[\"550e8400-e29b-41d4-a716-446655440020\"]"),
                        schema = @Schema(type = "string", format = "uuid", example = "550e8400-e29b-41d4-a716-446655440020"),
                        minItems = 1, maxItems = 8)
                List<@NotNull(message = "Seat ID is required") UUID> seatIds) {
        }

        record BookingResponse(
                @Schema(description = "Booking identifier.", example = "550e8400-e29b-41d4-a716-446655440030") UUID id,
                @Schema(description = "Booked showtime identifier.", example = "550e8400-e29b-41d4-a716-446655440010") UUID showtimeId,
                @Schema(description = "Booking state, including computed EXPIRED for elapsed holds.", example = "PENDING")
                BookingStatus status,
                @Schema(description = "Booking creation instant.", example = "2026-05-01T12:00:00Z") Instant createdAt,
                @Schema(description = "Hold expiry instant (10 minutes after creation).", example = "2026-05-01T12:10:00Z")
                Instant expiresAt,
                @ArraySchema(arraySchema = @Schema(description = "Seats and their prices copied when booked."),
                        schema = @Schema(implementation = BookedSeat.class,
                                example = "{\"seatId\":\"550e8400-e29b-41d4-a716-446655440020\",\"price\":100000}"))
                List<BookedSeat> seats,
                @Schema(description = "Total price in integer VND.", example = "100000") long totalPrice) {

                static BookingResponse from(Booking booking, Instant now) {
                        return new BookingResponse(booking.id(), booking.showtimeId(), booking.statusAt(now), booking.createdAt(),
                                booking.expiresAt(), booking.seats(), booking.totalPrice());
                }
        }

        @Schema(name = "PaymentRequest")
        record PaymentRequest(
                @Schema(description = "Optional payment gateway provider (defaults to configured provider).", example = "MOCK")
                PaymentProvider provider,
                @Schema(description = "Optional test token for MOCK provider (e.g. DECLINED, INSUFFICIENT_FUNDS, GATEWAY_ERROR).",
                        example = "OK")
                String simulationToken) {
        }

        record PaymentSummary(
                @Schema(description = "Payment transaction identifier.") UUID id,
                @Schema(description = "Payment provider used.", example = "MOCK") PaymentProvider provider,
                @Schema(description = "Unique transaction reference sent to gateway.") String txnRef,
                @Schema(description = "Idempotency key applied to this transaction.") String idempotencyKey,
                @Schema(description = "Charged amount in integer VND.", example = "100000") long amount,
                @Schema(description = "Payment status.", example = "SUCCEEDED") PaymentStatus status,
                @Schema(description = "Checkout redirect URL when provider is async (e.g. VNPAY).") String paymentUrl,
                @Schema(description = "Gateway transaction reference when completed.") String providerTransactionNo,
                @Schema(description = "Failure detail if declined.") String failureReason,
                @Schema(description = "Transaction creation instant.") Instant createdAt) {

                static PaymentSummary from(PaymentTransaction tx) {
                        if (tx == null) {
                                return null;
                        }
                        return new PaymentSummary(tx.id(), tx.provider(), tx.txnRef(), tx.idempotencyKey(), tx.amount(),
                                tx.status(), tx.paymentUrl(), tx.providerTransactionNo(), tx.failureReason(), tx.createdAt());
                }
        }

        record RefundSummary(
                @Schema(description = "Refund outbox identifier.") UUID id,
                @Schema(description = "Payment provider.", example = "MOCK") PaymentProvider provider,
                @Schema(description = "Refund idempotency key.") String idempotencyKey,
                @Schema(description = "Refund amount in integer VND.", example = "100000") long amount,
                @Schema(description = "Outbox refund status.", example = "SUCCEEDED") RefundStatus status,
                @Schema(description = "Number of delivery attempts.") int attempts,
                @Schema(description = "Gateway refund reference when succeeded.") String providerRefundRef,
                @Schema(description = "Last error message if retrying or failed.") String lastError,
                @Schema(description = "Creation instant.") Instant createdAt) {

                static RefundSummary from(PaymentRefund refund) {
                        return new RefundSummary(refund.id(), refund.provider(), refund.idempotencyKey(), refund.amount(),
                                refund.status(), refund.attempts(), refund.providerRefundRef(), refund.lastError(),
                                refund.createdAt());
                }
        }

        record PaymentBookingResponse(
                @Schema(description = "Booking identifier.", example = "550e8400-e29b-41d4-a716-446655440030") UUID id,
                @Schema(description = "Booked showtime identifier.", example = "550e8400-e29b-41d4-a716-446655440010") UUID showtimeId,
                @Schema(description = "Booking state, including computed EXPIRED for elapsed holds.", example = "CONFIRMED")
                BookingStatus status,
                @Schema(description = "Booking creation instant.", example = "2026-05-01T12:00:00Z") Instant createdAt,
                @Schema(description = "Hold expiry instant (10 minutes after creation).", example = "2026-05-01T12:10:00Z")
                Instant expiresAt,
                @ArraySchema(arraySchema = @Schema(description = "Seats and their prices copied when booked."),
                        schema = @Schema(implementation = BookedSeat.class,
                                example = "{\"seatId\":\"550e8400-e29b-41d4-a716-446655440020\",\"price\":100000}"))
                List<BookedSeat> seats,
                @Schema(description = "Total price in integer VND.", example = "100000") long totalPrice,
                @Schema(description = "Associated payment transaction details.") PaymentSummary payment) {

                static PaymentBookingResponse from(PaymentResult result, Instant now) {
                        Booking booking = result.booking();
                        return new PaymentBookingResponse(
                                booking.id(),
                                booking.showtimeId(),
                                booking.statusAt(now),
                                booking.createdAt(),
                                booking.expiresAt(),
                                booking.seats(),
                                booking.totalPrice(),
                                PaymentSummary.from(result.transaction()));
                }
        }

        record BookingPaymentsResponse(
                @Schema(description = "Booking identifier.") UUID bookingId,
                @Schema(description = "Payment transactions attempted for this booking, newest first.")
                List<PaymentSummary> payments,
                @Schema(description = "Refund outbox entries for this booking, newest first.")
                List<RefundSummary> refunds) {

                static BookingPaymentsResponse from(BookingPayments details) {
                        return new BookingPaymentsResponse(
                                details.bookingId(),
                                details.transactions().stream().map(PaymentSummary::from).toList(),
                                details.refunds().stream().map(RefundSummary::from).toList());
                }
        }
}