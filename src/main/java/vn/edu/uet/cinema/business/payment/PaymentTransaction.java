package vn.edu.uet.cinema.business.payment;

import java.time.Instant;
import java.util.UUID;

public record PaymentTransaction(
        UUID id,
        UUID bookingId,
        UUID customerId,
        PaymentProvider provider,
        String idempotencyKey,
        String txnRef,
        long amount,
        PaymentStatus status,
        String paymentUrl,
        String providerTransactionNo,
        String providerPayDate,
        String failureReason,
        Instant createdAt,
        Instant updatedAt) {

    public PaymentTransaction withPaymentUrl(String url, Instant now) {
        return new PaymentTransaction(id, bookingId, customerId, provider, idempotencyKey, txnRef, amount,
                status, url, providerTransactionNo, providerPayDate, failureReason, createdAt, now);
    }

    public PaymentTransaction succeeded(String transactionNo, String payDate, Instant now) {
        return new PaymentTransaction(id, bookingId, customerId, provider, idempotencyKey, txnRef, amount,
                PaymentStatus.SUCCEEDED, paymentUrl, transactionNo, payDate, null, createdAt, now);
    }

    public PaymentTransaction failed(String reason, Instant now) {
        String truncated = reason != null && reason.length() > 255 ? reason.substring(0, 255) : reason;
        return new PaymentTransaction(id, bookingId, customerId, provider, idempotencyKey, txnRef, amount,
                PaymentStatus.FAILED, paymentUrl, providerTransactionNo, providerPayDate, truncated, createdAt, now);
    }
}
