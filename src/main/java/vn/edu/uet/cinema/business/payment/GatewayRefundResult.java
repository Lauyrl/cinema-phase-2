package vn.edu.uet.cinema.business.payment;

public record GatewayRefundResult(
        boolean succeeded,
        String providerRefundRef,
        String errorMessage) {
}
