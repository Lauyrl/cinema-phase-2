package vn.edu.uet.cinema.business.payment;

import java.time.Instant;
import java.util.UUID;

public record GatewayRefundRequest(
        UUID refundId,
        UUID bookingId,
        String txnRef,
        String idempotencyKey,
        long amount,
        String providerTransactionNo,
        String providerPayDate,
        Instant originalCreatedAt,
        String reason) {
}
