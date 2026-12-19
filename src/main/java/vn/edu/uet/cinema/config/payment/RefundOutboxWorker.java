package vn.edu.uet.cinema.config.payment;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import vn.edu.uet.cinema.business.payment.PaymentService;

public class RefundOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(RefundOutboxWorker.class);

    private final PaymentService paymentService;
    private final PaymentProperties properties;

    public RefundOutboxWorker(PaymentService paymentService, PaymentProperties properties) {
        this.paymentService = paymentService;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${app.payment.refund-worker.fixed-delay:5000}")
    public void pollAndProcess() {
        try {
            int processed = paymentService.processDueRefunds(
                    Instant.now(),
                    properties.getRefundWorker().getBatchSize());
            if (processed > 0) {
                log.info("Processed {} due refund outbox item(s)", processed);
            }
        } catch (RuntimeException e) {
            log.error("Failed to process refund outbox batch", e);
        }
    }
}
