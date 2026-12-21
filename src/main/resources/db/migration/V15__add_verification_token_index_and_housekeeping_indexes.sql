CREATE UNIQUE INDEX uq_account_verification_token_hash
    ON account (verification_token_hash)
    WHERE verification_token_hash IS NOT NULL;

CREATE INDEX ix_booking_pending_expires_at
    ON booking (expires_at)
    WHERE status = 'PENDING';

CREATE INDEX ix_showtime_movie_starts_at
    ON showtime (movie_id, starts_at)
    WHERE status <> 'CANCELLED';
