package vn.edu.uet.cinema.persistence.booking;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app.booking")
class BookingContentionProperties {

    private BookingContentionStrategy contentionStrategy = BookingContentionStrategy.PESSIMISTIC_LOCK;
    private int optimisticMaxRetries = 3;
    private int queueStripes = 64;
    private int queueCapacity = 256;
    private Duration queueTimeout = Duration.ofSeconds(2);

    BookingContentionStrategy getContentionStrategy() {
        return contentionStrategy;
    }

    public void setContentionStrategy(BookingContentionStrategy contentionStrategy) {
        this.contentionStrategy = contentionStrategy == null
                ? BookingContentionStrategy.PESSIMISTIC_LOCK
                : contentionStrategy;
    }

    int getOptimisticMaxRetries() {
        return optimisticMaxRetries;
    }

    public void setOptimisticMaxRetries(int optimisticMaxRetries) {
        this.optimisticMaxRetries = Math.max(1, optimisticMaxRetries);
    }

    int getQueueStripes() {
        return queueStripes;
    }

    public void setQueueStripes(int queueStripes) {
        this.queueStripes = Math.max(1, queueStripes);
    }

    int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = Math.max(1, queueCapacity);
    }

    Duration getQueueTimeout() {
        return queueTimeout;
    }

    public void setQueueTimeout(Duration queueTimeout) {
        if (queueTimeout != null && !queueTimeout.isNegative() && !queueTimeout.isZero()) {
            this.queueTimeout = queueTimeout;
        }
    }
}
