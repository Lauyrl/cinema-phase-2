package vn.edu.uet.cinema.persistence.booking;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import vn.edu.uet.cinema.business.ConflictException;

/**
 * Serializes booking attempts per {@code showtimeId} across a bounded pool of single-threaded stripe executors.
 */
@Component
class StripedBookingQueue {

    private final ThreadPoolExecutor[] executors;
    private final Duration timeout;

    StripedBookingQueue(BookingContentionProperties properties) {
        int stripes = properties.getQueueStripes();
        int capacity = properties.getQueueCapacity();
        this.timeout = properties.getQueueTimeout();
        this.executors = new ThreadPoolExecutor[stripes];
        for (int i = 0; i < stripes; i++) {
            final int stripe = i;
            ThreadFactory factory = runnable -> {
                Thread thread = new Thread(runnable, "booking-queue-" + stripe);
                thread.setDaemon(true);
                return thread;
            };
            this.executors[i] = new ThreadPoolExecutor(
                    1,
                    1,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(capacity),
                    factory,
                    new ThreadPoolExecutor.AbortPolicy());
        }
    }

    <T> T execute(UUID showtimeId, Supplier<T> task) {
        ThreadPoolExecutor executor = executors[Math.floorMod(showtimeId.hashCode(), executors.length)];
        Future<T> future = null;
        try {
            future = executor.submit(task::get);
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException | TimeoutException e) {
            if (future != null) {
                future.cancel(true);
            }
            throw new ConflictException("Seats are being booked by others right now, try again");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (future != null) {
                future.cancel(true);
            }
            throw new ConflictException("Seats are being booked by others right now, try again");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Booking queue execution failed", cause);
        }
    }

    @PreDestroy
    void shutdown() {
        for (ThreadPoolExecutor executor : executors) {
            executor.shutdownNow();
        }
    }
}
