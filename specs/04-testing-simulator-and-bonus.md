# Step 4 Spec: Testing, Simulator & Bonus Features (`G1`, `G2`, Bonus)

## Scope
Implement comprehensive concurrency & integration tests (`G1`), the 100-rider / 200–300-order load simulator (`G2`), and high-value bonus features (`+30 pts`).

---

## 1. Concurrency & Integration Tests (`G1`)
- **Packages**: `src/test/java/com/tomato/...`
- **Infra**: `@SpringBootTest` + `@Testcontainers` (PostgreSQL 16 + Redis 7 containers via `GenericContainer` / `@ServiceConnection`).
- **Required Test Suites**:
  1. `DispatchConcurrencyTest`:
     - **Double-assignment race**: Create 1 `READY` order and 1 `PENDING` offer (or multiple concurrent `accept` calls via `ExecutorService` + `CountDownLatch` from 5 threads) → assert **exactly 1** returns `200 OK`, all others return `409 Conflict`, and `orders.rider_id` is set once.
     - **Capacity race**: Rider with `capacity = 2` receives 3 concurrent `accept` calls for 3 different `READY` orders → assert **exactly 2** succeed (`200`), 3rd returns `409 Conflict` (`RIDER_AT_CAPACITY`), and `riders.active_orders_count == 2`.
     - **Expired offer race**: Offer with `expires_at` in the past → `POST /accept` returns `409 Conflict` (`OFFER_EXPIRED`).
  2. `OrderStateMachineTest`:
     - Idempotent `POST /api/orders`: same `Idempotency-Key` + same body returns same `order.id`; same key + different body returns `409`.
     - Illegal transitions (`PLACED → READY`, `PLACED → ACCEPTED` via HTTP, `DELIVERED → CANCELLED`) → `409`.
  3. `PaymentWebhookTest`:
     - Forged `X-Signature` → `401`.
     - Stale timestamp (`> 300s` old) → `401`.
     - Valid signature → `200`, transitions `PLACED → ACCEPTED`.
     - Replayed `event.id` → `200`, no duplicate `order_events` or state changes.
  4. `LocationOfflineTest`:
     - Rider pings location → appears in Redis `GEO` and `rider:hb:<id>` exists.
     - When `rider:hb:<id>` expires/is deleted → rider is excluded from dispatch.

---

## 2. Load & Movement Simulator (`G2`)
- **File**: `scripts/simulate.py` (or `scripts/Simulate.java`)
- **Behavior**:
  1. Calls `POST /api/eval/actors` with `riders=100`, `restaurants=10`, `customers=50`, `rider_capacity=2`.
  2. Spawns async loop sending `POST /api/riders/{id}/location` every **5 seconds** for all 100 riders (random walk around `near`).
  3. Over 2 minutes, creates **200–300 orders** (`POST /api/orders` with unique `Idempotency-Key`), signs and posts `payment.succeeded` to `POST /api/payments/webhook`, and marks orders `READY` via `POST /api/orders/{id}/status`.
  4. Polls `GET /api/riders/{id}/offers` and calls `POST /api/riders/{id}/offers/{offerId}/accept`, then progresses orders through `PICKED_UP → DELIVERED`.
  5. **Assertions**:
     - Zero double assignments across all orders.
     - Zero riders exceeding `capacity = 2`.
     - Summary metrics printed: total orders, dispatched %, p50/p95 time-to-assign, total location pings/sec.

---

## 3. Bonus Features (`+30 pts`)
1. **Route Batching (2 orders per rider)**:
   - In `DispatchWorker`: when evaluating a rider with `active_orders_count == 1` (`< capacity`), allow matching a second `READY` order if the restaurant and dropoff are within a `2 km` detour of the rider's current active order route.
2. **Surge-Aware Assignment**:
   - Compute demand/supply ratio (`pending_ready_orders / online_available_riders`).
   - Prioritize oldest `READY` orders first (FIFO / priority queue) and attach `surge_multiplier` to order/tracking metadata when ratio > `1.5`.
3. **Rate Limiting**:
   - Redis sliding-window / token-bucket filter (`OncePerRequestFilter`) returning `429 Too Many Requests` (`RATE_LIMIT_EXCEEDED`) with `Retry-After` header when a client exceeds limits (with higher threshold for rider location pings).
