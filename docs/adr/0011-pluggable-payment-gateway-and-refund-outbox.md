# ADR 0011: Pluggable payment gateway (Mock and VNPay Sandbox), idempotency, and refund outbox

English | [Tiếng Việt](0011-pluggable-payment-gateway-and-refund-outbox.vi.md)

- Status: Accepted
- Date: 2026-12-18
- Related: Issue #2 (Simulated payment), [ADR 0001](0001-framework-free-business-layer.md), [ADR 0004](0004-seat-contention-via-unique-constraint-and-lazy-holds.md), [ADR 0005](0005-showtime-cancellation-in-one-adapter-transaction.md), [ADR 0010](0010-multi-instance-and-load-balancer.md)

## Context

In Phase 1, `POST /api/bookings/{id}/payment` moved a booking straight from `PENDING` to `CONFIRMED` in the database:

- There was no payment transaction ledger, no way to simulate declined cards, and no idempotency key guarding against duplicate retries.
- No external payment gateway (such as VNPay Sandbox) was integrated.
- When an Admin cancelled a Showtime ([ADR 0005](0005-showtime-cancellation-in-one-adapter-transaction.md)), bookings turned `REFUNDED` in the database without calling any gateway to return money.
- Making HTTP calls to a gateway inside the cancellation transaction or while holding database row locks would tie up the HikariCP connection pool and break atomicity.

## Architectural decision

Use a pluggable payment gateway design combined with idempotency keys and a transactional outbox for asynchronous refunds:

1. Separate ports and adapters per ADR 0001. The JDK-only `business.payment` package defines `PaymentService` plus interfaces for payment gateways, VNPay callback signature verification, payment storage, and refund storage. The `config.payment` package supplies two adapters:
   - `MockPaymentGateway` (enabled when `PAYMENT_PROVIDER=MOCK`, the default for CI, Testcontainers, and k6) runs synchronously and keeps `loadtest/k6/book.js` working without internet calls. Callers can pass a simulation token to test card declines, insufficient funds, or gateway errors; those return HTTP `402 Payment Required` in RFC 9457 Problem Details format.
   - `VnPayPaymentGateway` (enabled when `PAYMENT_PROVIDER=VNPAY`) builds a VNPay 2.1.0 checkout URL signed with HMAC-SHA512 and sets VNPay's checkout deadline (`vnp_ExpireDate`) to match the booking's Hold expiry time. Initiating payment returns `202 Accepted` with the redirect URL.
2. Confirm VNPay payments asynchronously through IPN and the browser return URL.
   - `GET /api/payments/vnpay/ipn` (Instant Payment Notification from VNPay's servers) verifies the HMAC-SHA512 signature, checks that VNPay's reported amount (`vnp_Amount`, sent in hundredths of a VND) matches the booking total multiplied by 100, handles repeated callbacks idempotently using VNPay's standard response codes (`00` for confirmed, `01` for order not found, `02` for already confirmed, `04` for invalid amount, `97` for invalid checksum), confirms the booking, and saves VNPay's transaction number and payment timestamp for future refunds.
   - `GET /api/payments/vnpay/return` verifies the signature so the browser can show a payment result without confirming the booking in place of IPN.
   - If an IPN arrives late (after the Hold expired or the Showtime was cancelled), the service automatically queues a compensating refund row in `payment_refund`.
3. Keep the payment ledger independent of Pending Booking deletion (ADR 0004). The `payment_transaction` and `payment_refund` tables (`V14__create_payment_tables.sql`) store the booking ID as a plain value without a foreign key to `booking`, so financial history survives after expired or abandoned Holds are deleted. A database unique constraint on the idempotency key stops both parallel and sequential retries across multiple instances (`app-1` and `app-2`) from charging twice.
4. Process refunds asynchronously through a transactional outbox. When an Admin cancels a Showtime in `JpaShowtimeRepository.cancel(...)`, the same transaction that marks paid bookings as refunded inserts one pending refund row per booking into `payment_refund` (ignoring duplicates by idempotency key, formatted with a showtime-cancel prefix and the booking ID). On each instance, `RefundOutboxWorker` polls for due refunds using `SELECT ... FOR UPDATE SKIP LOCKED` with a time-limited lease so workers never grab the same row. Failed refunds retry with exponential backoff up to the configured maximum attempts; exhausted entries become `FAILED` and trigger the `PaymentRefundFailed` Prometheus alert.

## Consequences and trade-offs

- CI and k6 load tests keep running reliably on `PAYMENT_PROVIDER=MOCK` without hitting VNPay Sandbox rate limits or requiring external internet access.
- Switching to VNPay Sandbox requires setting the provider, merchant code (`VNPAY_TMN_CODE`), signing secret (`VNPAY_HASH_SECRET`), return URL (`VNPAY_RETURN_URL`), and exposing a public tunnel (such as Cloudflare Tunnel, ngrok, or a PaaS deployment) pointing to `/api/payments/vnpay/ipn`.
- All HTTP calls to payment gateways execute outside database transactions, protecting the connection pool and the row-locking invariants of ADRs 0004 and 0005.
