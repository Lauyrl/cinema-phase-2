package vn.edu.uet.cinema.business.payment;

public interface PaymentGateway {

    PaymentProvider provider();

    GatewayChargeResult charge(GatewayChargeRequest request);

    GatewayRefundResult refund(GatewayRefundRequest request);
}
