package vn.edu.uet.cinema.config.payment;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import vn.edu.uet.cinema.business.payment.GatewayChargeRequest;
import vn.edu.uet.cinema.business.payment.GatewayChargeResult;
import vn.edu.uet.cinema.business.payment.GatewayRefundRequest;
import vn.edu.uet.cinema.business.payment.GatewayRefundResult;
import vn.edu.uet.cinema.business.payment.PaymentGateway;
import vn.edu.uet.cinema.business.payment.PaymentProvider;
import vn.edu.uet.cinema.business.payment.PaymentStatus;

public class MockPaymentGateway implements PaymentGateway {

    private static final DateTimeFormatter PAY_DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    @Override
    public PaymentProvider provider() {
        return PaymentProvider.MOCK;
    }

    @Override
    public GatewayChargeResult charge(GatewayChargeRequest request) {
        String token = request.simulationToken() == null
                ? ""
                : request.simulationToken().strip().toUpperCase(Locale.ROOT);
        return switch (token) {
            case "DECLINED" -> new GatewayChargeResult(
                    PaymentStatus.FAILED, null, null, null, "Card was declined by issuer");
            case "INSUFFICIENT_FUNDS" -> new GatewayChargeResult(
                    PaymentStatus.FAILED, null, null, null, "Insufficient funds");
            case "GATEWAY_ERROR" -> new GatewayChargeResult(
                    PaymentStatus.FAILED, null, null, null, "Payment gateway temporarily unavailable");
            default -> new GatewayChargeResult(
                    PaymentStatus.SUCCEEDED,
                    null,
                    "MOCK-" + request.txnRef().substring(0, Math.min(12, request.txnRef().length())),
                    PAY_DATE_FORMAT.format(Instant.now()),
                    null);
        };
    }

    @Override
    public GatewayRefundResult refund(GatewayRefundRequest request) {
        String suffix = request.refundId().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        return new GatewayRefundResult(true, "MOCK-RF-" + suffix, null);
    }
}
