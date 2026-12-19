package vn.edu.uet.cinema.config.payment;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import vn.edu.uet.cinema.business.payment.GatewayChargeRequest;
import vn.edu.uet.cinema.business.payment.GatewayChargeResult;
import vn.edu.uet.cinema.business.payment.GatewayRefundRequest;
import vn.edu.uet.cinema.business.payment.GatewayRefundResult;
import vn.edu.uet.cinema.business.payment.InvalidPaymentRequestException;
import vn.edu.uet.cinema.business.payment.PaymentGateway;
import vn.edu.uet.cinema.business.payment.PaymentProvider;
import vn.edu.uet.cinema.business.payment.PaymentStatus;

public class VnPayPaymentGateway implements PaymentGateway {

    private static final ZoneId VIETNAM_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter VNPAY_DATE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .withZone(VIETNAM_ZONE);

    private final PaymentProperties.VnPayProperties properties;
    private final VnPaySigner signer;
    private final RestClient restClient;

    public VnPayPaymentGateway(PaymentProperties.VnPayProperties properties, VnPaySigner signer) {
        this.properties = properties;
        this.signer = signer;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(10));
        this.restClient = RestClient.builder().requestFactory(requestFactory).build();
    }

    @Override
    public PaymentProvider provider() {
        return PaymentProvider.VNPAY;
    }

    @Override
    public GatewayChargeResult charge(GatewayChargeRequest request) {
        ensureConfigured();
        Instant now = Instant.now();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("vnp_Version", "2.1.0");
        params.put("vnp_Command", "pay");
        params.put("vnp_TmnCode", properties.getTmnCode());
        params.put("vnp_Amount", String.valueOf(Math.multiplyExact(request.amount(), 100L)));
        params.put("vnp_CurrCode", "VND");
        params.put("vnp_TxnRef", request.txnRef());
        params.put("vnp_OrderInfo", "Thanh toan dat ve " + request.bookingId());
        params.put("vnp_OrderType", properties.getOrderType());
        params.put("vnp_Locale", properties.getLocale());
        params.put("vnp_ReturnUrl", properties.getReturnUrl());
        params.put("vnp_IpAddr", sanitizeIp(request.clientIp()));
        params.put("vnp_CreateDate", VNPAY_DATE.format(now));
        params.put("vnp_ExpireDate", VNPAY_DATE.format(request.expiresAt()));

        String paymentUrl = signer.buildPaymentUrl(properties.getPayUrl(), params, properties.getHashSecret());
        return new GatewayChargeResult(PaymentStatus.PENDING, paymentUrl, null, null, null);
    }

    @Override
    public GatewayRefundResult refund(GatewayRefundRequest request) {
        ensureConfigured();
        String requestId = UUID.randomUUID().toString().replace("-", "");
        String version = "2.1.0";
        String command = "refund";
        String tmnCode = properties.getTmnCode();
        String transactionType = "02"; // Full refund
        String txnRef = request.txnRef();
        String amount = String.valueOf(Math.multiplyExact(request.amount(), 100L));
        String transactionNo = request.providerTransactionNo() == null ? "" : request.providerTransactionNo();
        String transactionDate = request.providerPayDate() != null && !request.providerPayDate().isBlank()
                ? request.providerPayDate()
                : VNPAY_DATE.format(request.originalCreatedAt());
        String createBy = "system";
        String createDate = VNPAY_DATE.format(Instant.now());
        String ipAddr = "127.0.0.1";
        String orderInfo = "Hoan tien dat ve " + request.bookingId();

        String hashData = String.join("|",
                requestId, version, command, tmnCode, transactionType, txnRef, amount,
                transactionNo, transactionDate, createBy, createDate, ipAddr, orderInfo);
        String secureHash = VnPaySigner.hmacSha512(properties.getHashSecret(), hashData);

        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("vnp_RequestId", requestId);
        payload.put("vnp_Version", version);
        payload.put("vnp_Command", command);
        payload.put("vnp_TmnCode", tmnCode);
        payload.put("vnp_TransactionType", transactionType);
        payload.put("vnp_TxnRef", txnRef);
        payload.put("vnp_Amount", amount);
        payload.put("vnp_OrderInfo", orderInfo);
        payload.put("vnp_TransactionNo", transactionNo);
        payload.put("vnp_TransactionDate", transactionDate);
        payload.put("vnp_CreateBy", createBy);
        payload.put("vnp_CreateDate", createDate);
        payload.put("vnp_IpAddr", ipAddr);
        payload.put("vnp_SecureHash", secureHash);

        try {
            Map<String, Object> response = restClient.post()
                    .uri(properties.getApiUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            if (response == null) {
                return new GatewayRefundResult(false, null, "Empty response from VNPay refund API");
            }
            String responseCode = String.valueOf(response.getOrDefault("vnp_ResponseCode", ""));
            if ("00".equals(responseCode)) {
                Object refundNo = response.get("vnp_TransactionNo");
                return new GatewayRefundResult(true, refundNo == null ? requestId : String.valueOf(refundNo), null);
            }
            String msg = String.valueOf(response.getOrDefault("vnp_Message", "VNPay refund failed"));
            return new GatewayRefundResult(false, null, "VNPay refund error " + responseCode + ": " + msg);
        } catch (RuntimeException e) {
            return new GatewayRefundResult(false, null, "VNPay refund call failed: " + e.getMessage());
        }
    }

    private void ensureConfigured() {
        if (properties.getTmnCode() == null || properties.getTmnCode().isBlank()
                || properties.getHashSecret() == null || properties.getHashSecret().isBlank()) {
            throw new InvalidPaymentRequestException(
                    "VNPay is not configured (set VNPAY_TMN_CODE and VNPAY_HASH_SECRET)");
        }
    }

    private static String sanitizeIp(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return "127.0.0.1";
        }
        return "0:0:0:0:0:0:0:1".equals(clientIp) ? "127.0.0.1" : clientIp;
    }
}
