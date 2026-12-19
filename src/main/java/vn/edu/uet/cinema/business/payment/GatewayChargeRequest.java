package vn.edu.uet.cinema.business.payment;

import java.time.Instant;
import java.util.UUID;

public record GatewayChargeRequest(
        UUID paymentId,
        UUID bookingId,
        String txnRef,
        String idempotencyKey,
        long amount,
        Instant expiresAt,
        String clientIp,
        String simulationToken) {
}
