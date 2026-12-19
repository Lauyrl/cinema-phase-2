package vn.edu.uet.cinema.api.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.uet.cinema.business.booking.BookingStatus;
import vn.edu.uet.cinema.business.payment.PaymentService;
import vn.edu.uet.cinema.business.payment.PaymentStatus;
import vn.edu.uet.cinema.business.payment.VnPayIpnResult;
import vn.edu.uet.cinema.business.payment.VnPayReturnResult;

@RestController
@Tag(name = "Payments", description = "Payment gateway callbacks and transaction tracking.")
class VnPayCallbackController {

    private final PaymentService payments;

    VnPayCallbackController(PaymentService payments) {
        this.payments = payments;
    }

    @GetMapping("/api/payments/vnpay/ipn")
    @Operation(summary = "VNPay IPN callback", description = "Server-to-server Instant Payment Notification endpoint called by "
            + "VNPay Sandbox. Verifies the HMAC-SHA512 signature, validates the amount, confirms the booking idempotently, "
            + "and queues an automatic refund if the hold lapsed or the showtime was cancelled.")
    VnPayIpnResponse ipn(@RequestParam Map<String, String> params) {
        VnPayIpnResult result = payments.handleVnPayIpn(params, Instant.now());
        return new VnPayIpnResponse(result.rspCode(), result.message());
    }

    @GetMapping("/api/payments/vnpay/return")
    @Operation(summary = "VNPay return URL", description = "Browser redirect endpoint after customer completes checkout on "
            + "VNPay Sandbox. Verifies the HMAC-SHA512 signature and returns the current transaction and booking status.")
    VnPayReturnResponse returnUrl(@RequestParam Map<String, String> params) {
        VnPayReturnResult result = payments.handleVnPayReturn(params, Instant.now());
        return new VnPayReturnResponse(
                result.txnRef(),
                result.bookingId(),
                result.paymentStatus(),
                result.bookingStatus(),
                result.responseCode(),
                result.amount(),
                result.message());
    }

    record VnPayIpnResponse(
            @JsonProperty("RspCode")
            @Schema(description = "VNPay IPN response code (00=Confirm Success, 01=Order not found, 02=Already confirmed, 04=Invalid amount, 97=Invalid Checksum).",
                    example = "00")
            String rspCode,
            @JsonProperty("Message")
            @Schema(description = "VNPay IPN response message.", example = "Confirm Success")
            String message) {
    }

    record VnPayReturnResponse(
            @Schema(description = "Merchant transaction reference.") String txnRef,
            @Schema(description = "Booking UUID.") UUID bookingId,
            @Schema(description = "Current payment transaction status.") PaymentStatus paymentStatus,
            @Schema(description = "Current booking status, if present.") BookingStatus bookingStatus,
            @Schema(description = "VNPay response code.", example = "00") String responseCode,
            @Schema(description = "Transaction amount in integer VND.", example = "100000") long amount,
            @Schema(description = "Summary message.", example = "Payment received") String message) {
    }
}
