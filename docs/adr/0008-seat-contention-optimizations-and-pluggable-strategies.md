# Seat contention optimizations and pluggable concurrency strategies

English | [Tiếng Việt](0008-seat-contention-optimizations-and-pluggable-strategies.vi.md)

## Context

In the Phase 1 capacity baseline ([loadtest-baseline.md](../loadtest-baseline.md)), the `contention` and `race` scenarios broke at 300-600 it/s (200-400 it/s highest held) while PostgreSQL spent 51-149 s per step reading which Seats were already taken (joining bookings with booked seats). Losing inserts also triggered full transaction rollbacks and scanned every occupied Seat in the Showtime to build `409` responses ([ADR 0004](0004-seat-contention-via-unique-constraint-and-lazy-holds.md)). On top of that, `JpaAuditoriumRepository` re-read immutable auditorium seat layouts on every browse and booking request.

## Decision

### Indexes and cheaper seat-status queries (`V11` and `BookingEntityRepository`)

Migration `V11` adds three indexes and a version column to cut query cost:

- A partial index on active bookings (`ix_booking_showtime_active`, covering only Pending and Confirmed rows per Showtime and their expiry timestamp), so PostgreSQL ignores historical or refunded rows during occupancy checks.
- A covering index on booked seats (`ix_booked_seat_showtime_booking`, indexed by showtime and booking while storing the seat ID alongside it), allowing occupancy joins to be satisfied directly from the index.
- An index on customer booking history (`ix_booking_customer_created`, sorted by newest creation time first) to speed up paginated customer lookups.

In `BookingEntityRepository`, a targeted occupancy query (`findTakenSeatIds`) inspects only the Seats requested by the caller rather than scanning the entire Showtime. It serves both the pre-insert fast-path rejection and the list of taken Seats returned in `409` errors, keeping the caller's original seat order. Expired-hold cleanup was also split out of a single `OR` query into two separate deletes (one for the Customer's own lapsed Hold and one for lapsed Holds on the requested Seats) so PostgreSQL can pick a dedicated index for each.

### Auditorium layout cache (`JpaAuditoriumRepository`)

Because an auditorium's layout never changes after creation, `JpaAuditoriumRepository` caches immutable `Auditorium` objects in a bounded in-memory `ConcurrentHashMap`. Deleting an auditorium removes its cache entry, and saving updates it.

### Four pluggable seat contention strategies

The `app.booking.contention-strategy` setting selects how concurrent writes to the same Showtime are coordinated:

- `UNIQUE_CONSTRAINT` runs the fast-path occupancy check, then inserts directly and lets PostgreSQL's `UNIQUE(showtime_id, seat_id)` constraint decide the winner, retrying once if two expired-hold deletes deadlock. This keeps the Phase 1 strategy while adding Phase 2's index and query optimizations.
- `PESSIMISTIC_LOCK` (the default) runs the fast-path check, then acquires transaction-scoped PostgreSQL advisory locks (`pg_advisory_xact_lock`) for the requested seats in deterministic sorted seat-ID order. It re-checks which seats are taken while holding the lock before inserting, preventing unique-constraint rollbacks and seat-order deadlocks.
- `OPTIMISTIC_LOCK` runs the fast-path check, then attempts a conditional update that increments the Showtime's `version` column only when it is still scheduled and matches the version read earlier. When contention happens on non-overlapping seats, it retries up to `app.booking.optimistic-max-retries` times; if the target seats were taken in the meantime, it fails fast with `409`.
- `BOOKING_QUEUE` runs the fast-path check, then dispatches the write into a bounded pool of single-thread executors partitioned by Showtime ID (`StripedBookingQueue`), serializing writes for the same Showtime inside the application process before they hit PostgreSQL.

### Telemetry and compatibility

To compare strategies fairly, booking persistence exports four Micrometer metrics tagged by strategy name: the count of requests turned away early by the fast-path check (`cinema.bookings.fastpath.rejected`), total attempts broken down by outcome (`cinema.bookings.contention.attempts`), retries caused by deadlocks or version conflicts (`cinema.bookings.contention.retries`), and persistence latency (`cinema.bookings.contention.duration`).

The `booking` and `booked_seat` tables (and the `UNIQUE(showtime_id, seat_id)` constraint) stay the single source of truth, so `loadtest/seed.sql` and all `409` Problem Details checks in `loadtest/k6/lib/conflicts.js` continue working unchanged.

## Benchmarking with k6

To compare strategies against the Phase 1 baseline, run the k6 `contention` and `race` scenarios with the strategy environment variable:

```bash
BOOKING_CONTENTION_STRATEGY=PESSIMISTIC_LOCK   # or UNIQUE_CONSTRAINT, OPTIMISTIC_LOCK, BOOKING_QUEUE
```

## Consequences

- `PESSIMISTIC_LOCK` and `OPTIMISTIC_LOCK` remain safe across multiple application instances because locking and versioning live in PostgreSQL. `BOOKING_QUEUE` serializes only inside a single JVM process and still relies on `UNIQUE(showtime_id, seat_id)` across instances.
- `OPTIMISTIC_LOCK` serializes concurrent updates on the single Showtime row's version counter, trading throughput on a hot Showtime for zero advisory lock overhead.
