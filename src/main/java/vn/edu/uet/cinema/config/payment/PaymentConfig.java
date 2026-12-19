package vn.edu.uet.cinema.config.payment;

import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import vn.edu.uet.cinema.business.booking.BookingMetrics;
import vn.edu.uet.cinema.business.booking.BookingRepository;
import vn.edu.uet.cinema.business.payment.PaymentGateway;
import vn.edu.uet.cinema.business.payment.PaymentMetrics;
import vn.edu.uet.cinema.business.payment.PaymentProvider;
import vn.edu.uet.cinema.business.payment.PaymentRefundRepository;
import vn.edu.uet.cinema.business.payment.PaymentRepository;
import vn.edu.uet.cinema.business.payment.PaymentService;

@Configuration
@EnableConfigurationProperties(PaymentProperties.class)
public class PaymentConfig {

    @Bean
    VnPaySigner vnPaySigner(PaymentProperties properties) {
        return new VnPaySigner(properties.getVnpay());
    }

    @Bean
    MockPaymentGateway mockPaymentGateway() {
        return new MockPaymentGateway();
    }

    @Bean
    VnPayPaymentGateway vnPayPaymentGateway(PaymentProperties properties, VnPaySigner signer) {
        return new VnPayPaymentGateway(properties.getVnpay(), signer);
    }

    @Bean
    PaymentService paymentService(
            BookingRepository bookings,
            PaymentRepository payments,
            PaymentRefundRepository refunds,
            MockPaymentGateway mockGateway,
            VnPayPaymentGateway vnPayGateway,
            VnPaySigner vnPaySigner,
            BookingMetrics bookingMetrics,
            PaymentMetrics paymentMetrics,
            PaymentProperties properties) {
        Map<PaymentProvider, PaymentGateway> gateways = Map.of(
                PaymentProvider.MOCK, mockGateway,
                PaymentProvider.VNPAY, vnPayGateway);
        return new PaymentService(
                bookings,
                payments,
                refunds,
                gateways,
                properties.getDefaultProvider(),
                vnPaySigner,
                bookingMetrics,
                paymentMetrics,
                properties.getRefundWorker().getMaxAttempts(),
                properties.getRefundWorker().getLeaseDuration());
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "app.payment.refund-worker.enabled", havingValue = "true", matchIfMissing = true)
    static class RefundWorkerSchedulingConfig {

        @Bean
        RefundOutboxWorker refundOutboxWorker(PaymentService paymentService, PaymentProperties properties) {
            return new RefundOutboxWorker(paymentService, properties);
        }
    }
}
