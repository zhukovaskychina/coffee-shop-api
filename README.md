# Coffee Shop · Order and Checkout API

A customer orders two cappuccinos and one croissant. The shop quotes **$11.50**. The first payment is declined. The second succeeds, but the customer loses the response and retries. The shop should deduct stock once and show the same paid order on the receipt and in the owner’s queue.

This Java 17 and Spring Boot API implements that flow for one shop. **Creating an order fixes the price. Approving payment commits the sale.** Customers can leave a cart unpaid without tying up inventory. The trade-off is that a pending order can run out of stock before payment.

[Run locally](#run-locally) · [Try the demo](#exercise-all-six-endpoints) · [Run the tests](#run-automated-tests) · [OpenAPI contract](openapi.yaml)

## Architecture

The service is a modular monolith with one Spring Boot process and one MySQL 8.4 database. The payment decision is simulated inside the process. That lets InnoDB commit the inventory changes, payment timestamp, attempt history and retry result in one transaction.

```mermaid
flowchart TD
    Customer[Customer] --> HTTP
    Owner[Shop owner] -->|HTTP Basic| HTTP
    subgraph API [Spring Boot API]
        HTTP[Request tracing and Spring Security]
        HTTP --> Menu[MenuController]
        HTTP --> Orders[OrderController]
        Menu --> Catalog
        Orders --> Checkout
        Checkout -->|Read menu| Catalog
        Checkout -->|Calculate quote| Pricing
        Checkout -->|Run writes| TX[CheckoutTransactions]
        Checkout -->|Claim or replay key| Log[RequestLog]
        Checkout -->|Read or update orders| Store[OrderStore]
    end
    Catalog --> DB[(MySQL 8.4 / InnoDB)]
    Log --> DB
    Store --> DB
```

The arrows show which components collaborate. For either POST, `Checkout` opens the transaction **before** claiming the request key. All JDBC work for that request joins the same transaction.

| Responsibility | Where to look | Design decision |
| --- | --- | --- |
| HTTP boundary | [SecurityConfig](src/main/java/shop/coffee/SecurityConfig.java), [OrderController](src/main/java/shop/coffee/OrderController.java), [ApiErrors](src/main/java/shop/coffee/ApiErrors.java) | Authenticate the owner, validate input and map failures to HTTP responses with stable error codes. |
| Menu and pricing | [Catalog](src/main/java/shop/coffee/Catalog.java), [Pricing](src/main/java/shop/coffee/Pricing.java) | Load a consistent menu, then calculate a quote using only the cart and that snapshot. The pricing function needs no database. |
| Checkout rules | [Checkout](src/main/java/shop/coffee/Checkout.java), [CheckoutTransactions](src/main/java/shop/coffee/CheckoutTransactions.java) | Choose the isolation level, decide which transitions are legal and retry a confirmed deadlock victim as a whole transaction. |
| Persistence | [OrderStore](src/main/java/shop/coffee/OrderStore.java), [RequestLog](src/main/java/shop/coffee/RequestLog.java) | Use row locks and conditional updates to protect stock. Save the response alongside the business changes so a lost HTTP response can be recovered. |

## From menu to receipt

### 1. Quote the cart and save the order

[`GET /api/v1/menu`](src/main/java/shop/coffee/MenuController.java) lists enabled products, stock and active offers. The customer sends a name, product IDs and quantities to `POST /api/v1/orders`. The server reads current prices again under **REPEATABLE READ** so one quote uses a consistent set of products and offers.

The server merges duplicate lines, limits each product to 20 units, and checks availability. It calculates all amounts in integer USD cents. For each offer, the number of bundles is the smaller of the two remaining quantities. A unit used in one bundle cannot be used again.

| Calculation for the [sample cart](src/test/resources/reference_fixtures.json) | Cents |
| --- | ---: |
| Two cappuccinos at 450 plus one croissant at 350 | 1,250 |
| One eligible pair at 700 instead of 800 | −100 |
| **Amount due** | **1,150** |

The transaction stores the customer, currency, subtotal and discount in `shop_order`, plus the product names, unit prices and quantities in `order_line`. The response is HTTP 201 with `PENDING_PAYMENT`. Later price changes leave the order and receipt unchanged. Stock remains at 10 cappuccinos and 8 croissants until approval, when it drops to 8 and 7.

### 2. Decide payment under a lock

`POST /api/v1/orders/{orderId}/payments/mock` accepts exactly `DECLINE` or `APPROVE`. For a new key, checkout uses **READ COMMITTED** and locks the order with `SELECT ... FOR UPDATE` before inspecting its state. A second request for this order waits and then sees the committed result.

```mermaid
sequenceDiagram
    participant C as Customer
    participant A as Checkout API
    participant D as MySQL
    C->>A: Create order with key order-001
    A->>D: Commit price snapshot and order-001 result
    A-->>C: 201 PENDING_PAYMENT, 1150 cents
    C->>A: DECLINE with key decline-001
    A->>D: Lock order, record decline and commit decline-001 result
    A-->>C: 200 DECLINED, stock unchanged
    C->>A: APPROVE with key approve-001
    A->>D: Lock order and deduct stock conditionally
    A->>D: Set paid_at, record approval and save approve-001 result
    D-->>A: Commit all changes together
    A--xC: Response lost after commit
    C->>A: Retry APPROVE with key approve-001
    A->>D: Read committed approve-001 result
    A-->>C: 200 APPROVED, original payment time
```

If the client sends another approval with a **different** key, the request has no saved response. The order lock still protects the sale. The waiting request sees `paid_at` and returns the same payment time without deducting stock again.

| Order before the request | Decision with a fresh key | HTTP result | Effect |
| --- | --- | --- | --- |
| Pending | `DECLINE` | 200 `DECLINED` | Record the attempt. Leave the order pending and stock unchanged. |
| Pending | `APPROVE`, all items available | 200 `APPROVED` | Deduct stock, set `paid_at` and record one approval. |
| Pending | `APPROVE`, an item is unavailable | 409 `INSUFFICIENT_STOCK` | Roll back every deduction and the key claim. Leave the order pending. |
| Paid | `APPROVE` | 200 `APPROVED` | Return the original paid order. No new attempt or deduction. |
| Paid | `DECLINE` | 409 `ORDER_ALREADY_PAID` | Keep the completed sale intact. |

### 3. Resolve competition for the last item

Two **different** orders can both pass the initial stock check. They lock different order rows, so each payment must also check stock as it writes. [OrderStore.approve](src/main/java/shop/coffee/OrderStore.java) processes lines in ascending item ID order to reduce deadlocks.

```sql
UPDATE product SET stock = stock - ?
WHERE id = ? AND enabled AND stock >= ?
```

Suppose only one croissant remains. The first payment to commit takes it. The second update affects zero rows, so checkout throws an exception and Spring rolls back that transaction. Even if the second transaction already deducted two cappuccinos, those units return to stock. The losing order stays pending.

### 4. Read the result

A non-null `shop_order.paid_at` identifies a paid order. Three queries use that same fact.

| Endpoint | What the caller sees |
| --- | --- |
| `GET /api/v1/orders/{orderId}` | Current status, original price breakdown and payment time. The URL uses the UUID, separate from the display number such as `C-1001`. |
| `GET /api/v1/orders/{orderId}/receipt` | A receipt derived from the paid order and its saved lines. Before payment the API returns 409 `ORDER_NOT_PAID`. Reading a receipt creates no new record. |
| `GET /api/v1/owner/orders` | Paid orders only, earliest payment first. The display number breaks ties. The owner must authenticate with HTTP Basic. |

## Retries and recovery

Both POST endpoints require a case-sensitive `Idempotency-Key` of 8–128 characters. Generate one random key per logical request. Order creation uses a shop-wide key space. Each order has its own payment key space.

1. **Claim the key.** The primary key on `request_log(operation, request_key)` serializes concurrent requests with the same key. The server compares a SHA-256 fingerprint of the validated request. Changing a valid body under a recorded key returns 409 `IDEMPOTENCY_KEY_REUSED`.
2. **Commit or roll back together.** A successful request stores its response with the business changes. A decline is a completed payment attempt and consumes its key. A failed stock check rolls back the claim. The `payment_attempt` table records each new approval or decline once. In the example there are two attempts, one sale and one stock deduction per line.
3. **Replay the original answer.** After 24 hours the cleanup job can remove the full JSON response. The retained key, fingerprint, order ID and outcome let the service reconstruct it from the order snapshot. Compact records grow with the number of unique keys.

**A replay answers what happened to that request. A GET answers what the order looks like now.** Replaying the original create request after payment still returns `201 PENDING_PAYMENT`. Reading the order returns `PAID`.

| Situation | Client action |
| --- | --- |
| Response lost or commit outcome uncertain | Retry the identical body with the same key. Read the order to confirm its current state. |
| Payment declined and the customer wants another attempt | Send a new payment request with a new key. |
| Lock timeout or database unavailable | Respect `Retry-After` on HTTP 503 and reuse the original key. The server automatically retries only a confirmed MySQL deadlock victim, up to three total executions. |

[RequestTrace](src/main/java/shop/coffee/RequestTrace.java) gives each HTTP request a fresh `X-Request-Id`. Use it to find the matching route, duration and checkout events in `docker compose logs api`. Retries share an idempotency key but have different trace IDs.

## Scope and trade-offs

This local demo has no customer accounts. Anyone with an order UUID can read that order and invoke simulated payment. A public deployment would need customer authorization, TLS and managed secrets.

A real payment gateway cannot participate in this MySQL transaction. The [design note](docs/design.md#moving-beyond-mock-payments) outlines how to persist a provider reference, reconcile timeouts, deduplicate callbacks and handle a payment that succeeds after stock runs out.

## Run locally

With Docker Compose v2 or later and Linux containers, run the following in the directory containing `compose.yaml`.

```sh
docker compose up --build -d --wait
curl http://127.0.0.1:8080/actuator/health
curl http://127.0.0.1:8080/api/v1/menu
```

The health endpoint returns `{"status":"UP"}` after the database and all three migrations are ready. The first build downloads images and Maven dependencies. Set `APP_PORT` if 8080 is occupied. MySQL runs on the internal Compose network. `docker compose down` stops the demo and preserves data in the project volume. The menu is seeded once.

**Local demo only.** Use HTTP Basic with user `owner` and password `coffee-demo` on the owner endpoint. The service stores a BCrypt hash. The API is published on loopback. Keep demo credentials and simulated payments out of any public deployment.

### Local credentials and upgrades

On first initialization MySQL generates private root and application passwords inside Docker volumes. The API reads only the application password through Spring's configuration tree. Keep the `bootstrap` and `db-client` volumes with the `orders` volume. To select an application password, set `DB_PASSWORD` before first startup. Changing that environment variable alone does not rotate an existing database password.

For an existing demo database, use the same Compose project and start the updated stack. If the old installation used a custom `DB_PASSWORD`, provide it on the first upgrade. Otherwise the bootstrap script uses the previous demo application password for that existing volume. The upgrade preserves database accounts and migrates historical requests. Root credentials generated by older image settings may already appear in old logs. Treat those credentials as exposed and rotate them before any non-demo use.

## Exercise all six endpoints

From PowerShell, run the included script against a fresh instance. It reads the supplied cart, creates an order, declines an attempt, approves the next attempt, retries payment with a new key, then checks the order, receipt and paid queue.

```powershell
.\docs\demo.ps1 -RunId review-001
```

Running this command again with the same ID replays the original results. Choose a new ID for a new purchase. For a different port, pass `-BaseUrl http://127.0.0.1:8090`. Two cappuccinos and one croissant cost 1,250 cents before the 100-cent discount. The first successful purchase leaves 8 cappuccinos, 7 croissants and 12 cookies.

### Manual requests (Bash)

```bash
api=http://127.0.0.1:8080/api/v1
curl -sS "$api/menu"

curl -i "$api/orders" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: manual-order-01' \
  -d '{"customerName":"Alex","items":[{"itemId":"cappuccino","quantity":2},{"itemId":"croissant","quantity":1}]}'

# Use the UUID from the response's id field.
id='<order UUID>'
curl -i "$api/orders/$id"
curl -i "$api/orders/$id/payments/mock" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: manual-decline-01' -d '{"outcome":"DECLINE"}'
curl -i "$api/orders/$id/receipt"  # 409 ORDER_NOT_PAID
curl -i "$api/orders/$id/payments/mock" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: manual-approve-01' -d '{"outcome":"APPROVE"}'
curl -i "$api/orders/$id/receipt"
curl -i -u owner:coffee-demo "$api/owner/orders?status=PAID"
```

## Run automated tests

Install JDK 17 and Maven 3.9, with Docker running. The integration suite starts its own disposable MySQL 8.4 container through Testcontainers. It requires no host database, fixed port or running API.

```sh
mvn clean verify
```

- `PricingTest` checks pairing, unpaired items and duplicate line limits.
- `CheckoutTest` runs HTTP requests through Spring MVC and the security filters against InnoDB. It covers the supplied examples, malformed inputs, snapshots, replays, conflicts, inventory rollback, last-unit contention, simultaneous creation, concurrent payment, authentication and queue ordering.
- The suite validates the initial seed before resetting data. It runs all six operations through the OpenAPI validator, exercises real row-lock timeouts, simulates MySQL deadlock victim exceptions inside real transactions, and checks replay after cached responses expire.
- Surefire reports appear in `target/surefire-reports`. The application jar is `target/coffee-shop.jar`.

### Trace the design in the tests

| Scenario | Test in [CheckoutTest](src/test/java/shop/coffee/CheckoutTest.java) |
| --- | --- |
| Menu prices change after creation | `orderKeepsOriginalPricesAndReceiptAfterCatalogChange` |
| Two keys race to pay the same order | `concurrentPaymentsEvenWithDifferentKeysDeductOnce` |
| Two orders compete for one croissant | `onlyOnePurchaseWinsLastCroissant` |
| The last line fails after an earlier deduction | `insufficientSecondItemRollsBackFirstDeduction` |
| The client loses the approval response | `lostPaymentResponseCanBeRecoveredWithTheOriginalKey` |
| The cached JSON has expired | `expiredSnapshotsReplayWithoutCreatingOrdersOrPaymentAttempts` |

## Review guide

- [OpenAPI contract](openapi.yaml) and [reference data](src/test/resources/reference_fixtures.json)
- [Design decisions, failure handling and limitations](docs/design.md)
- [Flyway schema and seed data](src/main/resources/db/migration)
- [Application](src/main/java/shop/coffee) and [tests](src/test/java/shop/coffee)

## Third-party and AI assistance

The project uses Spring Boot, Spring MVC, Spring Security, JDBC, Jackson, Hibernate Validator, Flyway, MySQL Connector/J, JUnit, AssertJ and Testcontainers. The Atlassian OpenAPI validator runs only in tests. Maven manages dependency versions through the Spring Boot parent. The supplied API draft and reference fixture formed the baseline.

OpenAI Codex assisted with requirements analysis, design, implementation, test creation, local Docker verification and documentation. The automated tests and demo script are included for independent review.
