package vn.edu.uet.cinema.persistence.booking;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

interface BookingEntityRepository extends JpaRepository<BookingEntity, UUID> {

        @Query("""
                select b from BookingEntity b where b.customerId = :customerId
                and b.status = vn.edu.uet.cinema.business.booking.BookingStatus.PENDING and b.expiresAt > :now
                """)
        Optional<BookingEntity> findLivePending(UUID customerId, Instant now);

        List<BookingEntity> findByCustomerIdOrderByCreatedAtDesc(UUID customerId);

        Page<BookingEntity> findByCustomerId(UUID customerId, Pageable pageable);

        /** The conditional update of ADR 0004: only a live Hold can be paid. */
        @Modifying
        @Query(nativeQuery = true, value = """
                update booking set status = 'CONFIRMED' where id = :id and status = 'PENDING' and expires_at > :now
                """)
        int confirm(UUID id, Instant now);

        /** booked_seat rows go by ON DELETE CASCADE. */
        @Modifying
        @Query(nativeQuery = true, value = "delete from booking where id = :id and status = 'PENDING'")
        int deletePending(UUID id);

        /** Deletes lapsed Pending Holds across all showtimes; booked_seat rows go by ON DELETE CASCADE. */
        @Modifying
        @Query(nativeQuery = true, value = """
                delete from booking where status = 'PENDING' and expires_at <= :cutoff
                """)
        int deleteLapsedHoldsBefore(Instant cutoff);

        /**
         * Holds the Showtime row until commit, so a cancel waits for this Booking and then deletes it, or has already
         * committed and is seen here. Null if the Showtime does not exist.
         */
        @Query(nativeQuery = true, value = "select status from showtime where id = :showtimeId for share")
        String lockShowtimeStatus(UUID showtimeId);

        /** Lapsed Hold for the Customer, deleted separately so PostgreSQL can use customer index. */
        @Modifying
        @Query(nativeQuery = true, value = """
                delete from booking where customer_id = :customerId and status = 'PENDING' and expires_at <= :now
                """)
        void deleteCustomerLapsedPending(UUID customerId, Instant now);

        /** Lapsed Holds on the requested Seats in this Showtime; booked_seat rows go by ON DELETE CASCADE. */
        @Modifying
        @Query(nativeQuery = true, value = """
                delete from booking b
                where b.showtime_id = :showtimeId
                  and b.status = 'PENDING'
                  and b.expires_at <= :now
                  and b.id in (
                        select s.booking_id from booked_seat s
                        where s.showtime_id = :showtimeId and s.seat_id in (:seatIds)
                  )
                """)
        void deleteSeatLapsedHolds(UUID showtimeId, Collection<UUID> seatIds, Instant now);

        @Query(nativeQuery = true, value = """
                select s.seat_id as seatId, b.status as status
                from booked_seat s
                join booking b on b.id = s.booking_id and b.showtime_id = s.showtime_id
                where s.showtime_id = :showtimeId
                  and (b.status = 'CONFIRMED' or (b.status = 'PENDING' and b.expires_at > :now))
                """)
        List<OccupiedSeat> findOccupiedSeats(UUID showtimeId, Instant now);

        @Query(nativeQuery = true, value = """
                select s.seat_id
                from booked_seat s
                join booking b on b.id = s.booking_id and b.showtime_id = s.showtime_id
                where s.showtime_id = :showtimeId
                  and s.seat_id in (:seatIds)
                  and (b.status = 'CONFIRMED' or (b.status = 'PENDING' and b.expires_at > :now))
                """)
        List<UUID> findTakenSeatIds(UUID showtimeId, Collection<UUID> seatIds, Instant now);

        /** Acquires transaction-scoped PostgreSQL advisory locks on (showtimeId, seatId) in deterministic order. */
        @Query(nativeQuery = true, value = """
                with ordered as materialized (
                    select s.id from seat s where s.id in (:seatIds) order by s.id
                )
                select count(*) from (
                    select pg_advisory_xact_lock(
                        hashtextextended(cast(:showtimeId as text) || ':' || cast(ordered.id as text), 0)
                    ) from ordered
                ) locked
                """)
        long lockShowtimeSeats(UUID showtimeId, Collection<UUID> seatIds);

        @Query(nativeQuery = true, value = "select status as status, version as version from showtime where id = :showtimeId")
        ShowtimeState findShowtimeState(UUID showtimeId);

        @Modifying
        @Query(nativeQuery = true, value = """
                update showtime set version = version + 1
                where id = :showtimeId and status = 'SCHEDULED' and version = :expectedVersion
                """)
        int bumpShowtimeVersion(UUID showtimeId, long expectedVersion);

        interface OccupiedSeat {

                UUID getSeatId();

                String getStatus();
        }

        interface ShowtimeState {

                String getStatus();

                long getVersion();
        }
}