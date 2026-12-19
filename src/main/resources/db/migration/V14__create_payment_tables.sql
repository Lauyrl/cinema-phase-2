-- Payment transactions and refund outbox (ADR 0011).
-- booking_id has no foreign key to booking(id) because Pending bookings are deleted on expiry/abandon/cancel (ADR 0004),
-- while payment records must survive as an immutable ledger so late IPNs can still trigger automatic refunds.

CREATE TABLE payment_transaction (
    id                      uuid         PRIMARY KEY,
    booking_id              uuid         NOT NULL,
    customer_id             uuid         NOT NULL CONSTRAINT fk_payment_tx_customer REFERENCES account (id),
    provider                varchar(20)  NOT NULL CHECK (provider IN ('MOCK', 'VNPAY')),
    idempotency_key         varchar(128) NOT NULL CONSTRAINT uq_payment_tx_idempotency_key UNIQUE,
    txn_ref                 varchar(64)  NOT NULL CONSTRAINT uq_payment_tx_txn_ref UNIQUE,
    amount                  bigint       NOT NULL CHECK (amount > 0),
    status                  varchar(20)  NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    payment_url             text         NULL,
    provider_transaction_no varchar(128) NULL,
    provider_pay_date       varchar(20)  NULL,
    failure_reason          varchar(255) NULL,
    created_at              timestamptz  NOT NULL,
    updated_at              timestamptz  NOT NULL
);

CREATE INDEX idx_payment_tx_booking_id ON payment_transaction (booking_id, created_at DESC);
CREATE UNIQUE INDEX uq_payment_tx_booking_succeeded ON payment_transaction (booking_id) WHERE status = 'SUCCEEDED';

CREATE TABLE payment_refund (
    id                     uuid         PRIMARY KEY,
    booking_id             uuid         NOT NULL,
    payment_transaction_id uuid         NOT NULL CONSTRAINT fk_payment_refund_tx REFERENCES payment_transaction (id),
    provider               varchar(20)  NOT NULL CHECK (provider IN ('MOCK', 'VNPAY')),
    idempotency_key        varchar(128) NOT NULL CONSTRAINT uq_payment_refund_idempotency_key UNIQUE,
    amount                 bigint       NOT NULL CHECK (amount > 0),
    status                 varchar(20)  NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    attempts               int          NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_retry_at          timestamptz  NOT NULL,
    provider_refund_ref    varchar(128) NULL,
    last_error             varchar(500) NULL,
    created_at             timestamptz  NOT NULL,
    updated_at             timestamptz  NOT NULL
);

CREATE INDEX idx_payment_refund_due ON payment_refund (next_retry_at) WHERE status = 'PENDING';
CREATE INDEX idx_payment_refund_booking_id ON payment_refund (booking_id, created_at DESC);
