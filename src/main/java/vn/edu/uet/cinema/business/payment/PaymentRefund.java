package vn.edu.uet.cinema.business.payment;

import java.time.Instant;
import java.util.UUID;

public record PaymentRefund(
        UUID id,
        UUID bookingId,
        UUID paymentTransactionId,
        PaymentProvider provider,
        String idempotencyKey,
        long amount,
        RefundStatus status,
        int attempts,
        Instant nextRetryAt,
        String providerRefundRef,
        String lastError,
        Instant createdAt,
        Instant updatedAt) {

    public PaymentRefund succeeded(String refundRef, Instant now) {
        return new PaymentRefund(id, bookingId, paymentTransactionId, provider, idempotencyKey, amount,
                RefundStatus.SUCCEEDED, attempts, nextRetryAt, refundRef, null, createdAt, now);
    }

    public PaymentRefund retryLater(Instant nextRetry, String error, Instant now) {
        return new PaymentRefund(id, bookingId, paymentTransactionId, provider, idempotencyKey, amount,
                RefundStatus.PENDING, attempts, nextRetry, providerRefundRef, truncateError(error), createdAt, now);
    }

    public PaymentRefund failed(String error, Instant now) {
        return new PaymentRefund(id, bookingId, paymentTransactionId, provider, idempotencyKey, amount,
                RefundStatus.FAILED, attempts, nextRetryAt, providerRefundRef, truncateError(error), createdAt, now);
    }

    private static String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > 500 ? error.substring(0, 500) : error;
    }
}
