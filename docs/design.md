# Checkout design

## Boundaries and data

The controllers translate HTTP inputs into records. `Checkout` owns transaction boundaries. `Pricing` is a pure function. `Catalog`, `OrderStore` and `RequestLog` use parameterized JDBC statements on the same transactional connection. One MySQL transaction can therefore commit all effects of a simulated approval.

The menu is small enough to load as a single snapshot. Creation uses InnoDB repeatable read. Disabled products and bundles referencing them are hidden. The first consistent catalogue read fixes the snapshot for that transaction. Duplicate lines are grouped by item ID, with a maximum of 20 units per product. The server checks availability at creation without reserving stock. The customer submits only a name and selections.

The shop uses USD. Prices are integer cents with checked Java arithmetic. Each active offer consumes the smaller of the two remaining quantities. An offer with no saving is skipped. The fixture contains one offer. If future offers overlap, ID order determines priority and each unit can participate once. This policy does not optimize overlapping promotions.

Order lines store product names, unit prices and quantities. The header stores currency, subtotal and discount. Total and line amounts are derived from these immutable values. The public ID is a UUID. The separate display number uses the database sequence with a C- prefix. Gaps are acceptable.

## Retries and commit boundaries

Both POST endpoints require a nonblank, case-sensitive key of 8–128 characters. Creation has one shop-wide namespace. Payment keys are scoped to the order UUID. Clients should generate a random key per logical attempt.

1. Validate the request and fingerprint the typed JSON with SHA-256. Object field order and whitespace outside strings are immaterial. Array order and the exact customer name are significant.
2. Insert the key using a unique primary key and a no-op duplicate update. A competing writer waits on the same record. A locking read checks the stored fingerprint. A different valid body returns 409.
3. Replay an existing response, or perform the operation and store the original JSON response in the same transaction. The create response retains HTTP 201 and the original pending status even after payment. GET returns the current state.
4. Errors roll back the claim and all mutations. A simulated decline is a successful HTTP 200 result and consumes its key. Use a new key to try a different decision. If a connection fails around commit, retry the original body and key, then read the order to reconcile current state.

Full responses become eligible for removal after 24 hours. Every five minutes the service clears up to 500 expired JSON snapshots. The compact record (operation, key, fingerprint, order ID, outcome and recording time) persists with the order. A late retry reconstructs the response from immutable lines, the price snapshot and the original outcome. Both creation and declined attempts replay as pending with a null paid time even if payment has since succeeded. Retaining the small record prevents duplicate purchases. Storage for these records still grows with unique keys. Clients must keep order IDs and keys private.

The payment attempt table captures each new approved or declined decision in the order transaction. Replays and approvals of already paid orders produce no extra attempts. A rejected stock check rolls back the request and produces a rejection log only. Migration V3 backfills one approval per previously paid order and the original declines. Older decline times are unknown and remain null. Historical request recording times start at migration time.

## Approval under contention

Payment uses read committed. The transaction locks the order row by UUID before reading its state. Another attempt with a different key waits for that lock and observes the committed state. A non-null `paid_at` is the single source of truth for PAID.

| Current state | Attempt with a fresh key | Result |
| --- | --- | --- |
| Pending | DECLINE | HTTP 200, DECLINED, no stock change |
| Pending | APPROVE, enough stock | Decrement once, set paid time, return APPROVED |
| Pending | APPROVE, insufficient stock | HTTP 409, roll back every deduction, remain pending |
| Paid | APPROVE | Return the paid order with its original timestamp |
| Paid | DECLINE | HTTP 409, preserve the completed order |

All orders acquire product locks in ascending item ID order. Each conditional UPDATE requires an enabled product and enough remaining units. A zero row count throws a runtime exception, so Spring rolls back the entire transaction. The database also checks that stock stays nonnegative. A shared lock order reduces deadlock risk. A MySQL deadlock victim (error 1213) retries from the start in a new transaction, up to three executions in total. The service returns 503 with Retry-After on exhausted retries, lock wait timeouts or an unavailable connection. It never automatically retries an ambiguous commit. Use the same key to resolve an uncertain outcome.

The one receipt is a read-only projection of the paid order. It cannot be issued twice as a separate mutable record. Unpaid receipts return 409. The owner query joins the snapshots and sorts by paid time, display number and line item ID. The queue has no pagination in this exercise.

## API and deployment assumptions

The paths and successful response shapes follow the supplied contract. Version 1.1.0 documents JSON-only requests and responses, closed request objects, duplicate line limits and additional error responses. Duplicate JSON keys, unknown fields, malformed order IDs and non-exact payment decisions return 400. An omitted queue filter means PAID. An explicitly empty filter returns 400. Names must contain a non-whitespace character and use at most 80 Unicode code points. Invalid cart values return 422. Missing orders return 404. Business conflicts return 409. For requests reaching MVC, unsupported methods, response types and request types map to 405, 406 and 415. The owner security chain can reject unsafe HTTP methods earlier with 403. Negotiation happens before checkout writes. Errors carry a stable code and message.

A server-generated request ID links HTTP method, route template, status and duration to order numbers, payment outcomes, replays and rejection codes. Response logs represent the result returned to the caller, so a replayed approval does not imply another payment attempt.

The owner route uses stateless HTTP Basic authentication and a BCrypt password hash. Public routes do not process Basic credentials. The demo has no customer account. Anyone with an order UUID can access that order and invoke simulated payment. Logs omit request bodies, keys and authentication headers. Public use requires customer authorization, TLS, secret management, abuse controls and a real payment workflow.

## Moving beyond mock payments

A remote gateway cannot join this local transaction. Persist an attempt with a unique provider reference before calling the gateway. Authenticate callbacks, deduplicate provider events and reconcile timeouts by provider reference. Use an authorization and capture workflow or reservations to address stock changes between authorization and confirmation. Define compensation for a captured payment that cannot be fulfilled. Keep outbound network calls outside database locks.
