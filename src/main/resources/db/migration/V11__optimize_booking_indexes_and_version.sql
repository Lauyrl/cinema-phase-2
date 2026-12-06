-- Speeds up seat occupancy reads and lapsed-hold cleanup scoped to a showtime (baseline bottleneck).
CREATE INDEX ix_booking_showtime_active
    ON booking (showtime_id, status, expires_at)
    WHERE status IN ('PENDING', 'CONFIRMED');

-- Speeds up paginated customer booking history queries.
CREATE INDEX ix_booking_customer_created
    ON booking (customer_id, created_at DESC, id ASC);

-- Enables index-only scans when joining booked_seat to booking by showtime_id.
CREATE INDEX ix_booked_seat_showtime_booking
    ON booked_seat (showtime_id, booking_id) INCLUDE (seat_id);

-- Supports optimistic locking on showtime without breaking existing inserts or loadtest/seed.sql.
ALTER TABLE showtime
    ADD COLUMN version bigint NOT NULL DEFAULT 0;
