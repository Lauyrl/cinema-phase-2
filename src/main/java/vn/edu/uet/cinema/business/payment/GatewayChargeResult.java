package vn.edu.uet.cinema.business.payment;

public record GatewayChargeResult(
        PaymentStatus status,
        String paymentUrl,
        String providerTransactionNo,
        String providerPayDate,
        String failureReason) {
}
