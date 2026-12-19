package vn.edu.uet.cinema.config.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import vn.edu.uet.cinema.business.payment.PaymentProvider;

@ConfigurationProperties(prefix = "app.payment")
public class PaymentProperties {

    private PaymentProvider defaultProvider = PaymentProvider.MOCK;
    private VnPayProperties vnpay = new VnPayProperties();
    private RefundWorkerProperties refundWorker = new RefundWorkerProperties();

    public PaymentProvider getDefaultProvider() {
        return defaultProvider;
    }

    public void setDefaultProvider(PaymentProvider defaultProvider) {
        this.defaultProvider = defaultProvider;
    }

    public VnPayProperties getVnpay() {
        return vnpay;
    }

    public void setVnpay(VnPayProperties vnpay) {
        this.vnpay = vnpay;
    }

    public RefundWorkerProperties getRefundWorker() {
        return refundWorker;
    }

    public void setRefundWorker(RefundWorkerProperties refundWorker) {
        this.refundWorker = refundWorker;
    }

    public static class VnPayProperties {

        private String tmnCode = "";
        private String hashSecret = "";
        private String payUrl = "https://sandbox.vnpayment.vn/paymentv2/vpcpay.html";
        private String apiUrl = "https://sandbox.vnpayment.vn/merchant_webapi/api/transaction";
        private String returnUrl = "http://localhost:8080/api/payments/vnpay/return";
        private String orderType = "other";
        private String locale = "vn";

        public String getTmnCode() {
            return tmnCode;
        }

        public void setTmnCode(String tmnCode) {
            this.tmnCode = tmnCode;
        }

        public String getHashSecret() {
            return hashSecret;
        }

        public void setHashSecret(String hashSecret) {
            this.hashSecret = hashSecret;
        }

        public String getPayUrl() {
            return payUrl;
        }

        public void setPayUrl(String payUrl) {
            this.payUrl = payUrl;
        }

        public String getApiUrl() {
            return apiUrl;
        }

        public void setApiUrl(String apiUrl) {
            this.apiUrl = apiUrl;
        }

        public String getReturnUrl() {
            return returnUrl;
        }

        public void setReturnUrl(String returnUrl) {
            this.returnUrl = returnUrl;
        }

        public String getOrderType() {
            return orderType;
        }

        public void setOrderType(String orderType) {
            this.orderType = orderType;
        }

        public String getLocale() {
            return locale;
        }

        public void setLocale(String locale) {
            this.locale = locale;
        }
    }

    public static class RefundWorkerProperties {

        private boolean enabled = true;
        private Duration fixedDelay = Duration.ofSeconds(5);
        private int batchSize = 20;
        private Duration leaseDuration = Duration.ofSeconds(60);
        private int maxAttempts = 5;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getFixedDelay() {
            return fixedDelay;
        }

        public void setFixedDelay(Duration fixedDelay) {
            this.fixedDelay = fixedDelay;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public Duration getLeaseDuration() {
            return leaseDuration;
        }

        public void setLeaseDuration(Duration leaseDuration) {
            this.leaseDuration = leaseDuration;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }
    }
}
