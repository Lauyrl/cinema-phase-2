# Seat contention optimizations and pluggable concurrency strategies

## Context

In the Phase 1 capacity baseline ([loadtest-baseline.md](../loadtest-baseline.md)), the `contention` and `race` scenarios broke at 300–600 it/s (200–400 it/s highest held) while PostgreSQL spent 51–149 s per step on the seat-status query (`booking` joined with `booked_seat`), and losing inserts triggered full transaction rollbacks plus a full-showtime occupied-seat scan for `409` responses ([ADR 0004](0004-seat-contention-via-unique-constraint-and-lazy-holds.md)). Additionally, `JpaAuditoriumRepository` re-read immutable auditorium seat layouts on every browse and booking request.

## Decision

1. **Indexes and cheaper seat-status queries (`V11` + `BookingEntityRepository`)**
   - Add partial index `ix_booking_showtime_active` on `booking (showtime_id, status, expires_at) WHERE status IN ('PENDING', 'CONFIRMED')`, covering index `ix_booked_seat_showtime_booking` on `booked_seat (showtime_id, booking_id) INCLUDE (seat_id)`, and `ix_booking_customer_created` for customer history pagination.
   - Add `findTakenSeatIds(showtimeId, seatIds, now)` scoped only to the requested `seatIds` for both pre-insert fast-path checks and `409` error reporting, preserving the caller's seat order.
   - Split the `OR`-based lapsed-hold cleanup into `deleteCustomerLapsedPending` and `deleteSeatLapsedHolds` so PostgreSQL can use dedicated indexes.
2. **Auditorium layout cache (`JpaAuditoriumRepository`)**
   - Cache immutable `Auditorium` layouts in a bounded in-memory `ConcurrentHashMap` (evicted on `deleteById`, refreshed on `save`).
3. **Four pluggable seat contention strategies (`app.booking.contention-strategy`)**
   - `UNIQUE_CONSTRAINT`: Fast-path check + `UNIQUE(showtime_id, seat_id)` race with one deadlock retry (Phase 1 baseline behavior with Phase 2 query/index optimizations).
   - `PESSIMISTIC_LOCK` (default): Fast-path check + transaction-scoped PostgreSQL advisory locks (`pg_advisory_xact_lock`) acquired in deterministic `seat_id` order, re-checking `findTakenSeatIds` under lock before inserting to eliminate constraint-violation rollbacks and deadlocks.
   - `OPTIMISTIC_LOCK`: Fast-path check + conditional `UPDATE showtime SET version = version + 1 WHERE id = :id AND status = 'SCHEDULED' AND version = :expectedVersion`, retrying up to `app.booking.optimistic-max-retries` times when contention is on non-overlapping seats, or failing fast with `409` if the target seats were taken.
   - `BOOKING_QUEUE`: Fast-path check + bounded per-`showtimeId` striped single-thread executors (`StripedBookingQueue`) serializing writes per showtime in-process before reaching PostgreSQL.
4. **Telemetry & compatibility**
   - Emit `cinema.bookings.fastpath.rejected`, `cinema.bookings.contention.attempts`, `cinema.bookings.contention.retries`, and `cinema.bookings.contention.duration` tagged by `strategy`.
   - Keep `booking` and `booked_seat` (`UNIQUE(showtime_id, seat_id)`) as the single source of truth so `loadtest/seed.sql` and all `409` Problem Details contracts (`loadtest/k6/lib/conflicts.js`) remain unchanged.

## Benchmarking with k6

To compare strategies against the Phase 1 baseline, run the k6 `contention` and `race` scenarios with:

```bash
BOOKING_CONTENTION_STRATEGY=PESSIMISTIC_LOCK   # or UNIQUE_CONSTRAINT, OPTIMISTIC_LOCK, BOOKING_QUEUE
```

## Consequences

- `PESSIMISTIC_LOCK` and `OPTIMISTIC_LOCK` remain safe across multiple app instances because locking/versioning lives in PostgreSQL; `BOOKING_QUEUE` serializes within a single JVM instance (and relies on `UNIQUE(showtime_id, seat_id)` across instances).
- `OPTIMISTIC_LOCK` serializes concurrent updates on the same `showtime.version` row, which trades multi-seat throughput on a single hot showtime for zero advisory lock overhead.
