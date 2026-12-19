package vn.edu.uet.cinema.business.payment;

public interface PaymentMetrics {

    PaymentMetrics NOOP = new PaymentMetrics() {
        @Override
        public void recordPaymentInitiated(String provider) {
        }

        @Override
        public void recordPaymentSucceeded(String provider) {
        }

        @Override
        public void recordPaymentFailed(String provider, String reason) {
        }

        @Override
        public void recordRefundEnqueued(String reason) {
        }

        @Override
        public void recordRefundSucceeded(String provider) {
        }

        @Override
        public void recordRefundFailed(String provider) {
        }
    };

    void recordPaymentInitiated(String provider);

    void recordPaymentSucceeded(String provider);

    void recordPaymentFailed(String provider, String reason);

    void recordRefundEnqueued(String reason);

    void recordRefundSucceeded(String provider);

    void recordRefundFailed(String provider);
}
