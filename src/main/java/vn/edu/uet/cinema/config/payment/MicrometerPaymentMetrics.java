package vn.edu.uet.cinema.config.payment;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import vn.edu.uet.cinema.business.payment.PaymentMetrics;

@Component
class MicrometerPaymentMetrics implements PaymentMetrics {

    private final MeterRegistry registry;

    MicrometerPaymentMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void recordPaymentInitiated(String provider) {
        registry.counter("cinema.payments.initiated", "provider", provider).increment();
    }

    @Override
    public void recordPaymentSucceeded(String provider) {
        registry.counter("cinema.payments.succeeded", "provider", provider).increment();
    }

    @Override
    public void recordPaymentFailed(String provider, String reason) {
        registry.counter("cinema.payments.failed", "provider", provider, "reason", reason).increment();
    }

    @Override
    public void recordRefundEnqueued(String reason) {
        registry.counter("cinema.refunds.enqueued", "reason", reason).increment();
    }

    @Override
    public void recordRefundSucceeded(String provider) {
        registry.counter("cinema.refunds.succeeded", "provider", provider).increment();
    }

    @Override
    public void recordRefundFailed(String provider) {
        registry.counter("cinema.refunds.failed", "provider", provider).increment();
    }
}
