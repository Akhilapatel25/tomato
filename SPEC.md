# Tomato Live — Backend Technical Specification

## 1. Overview & Scale Targets
**Tomato Live** is an order dispatch and live tracking backend designed to handle **50,000 orders/day** (~0.6 orders/sec average, ~3–5 orders/sec peak) in a single city.

### Core Guarantees
- **Fast Assignment**: Nearest available rider offered within seconds when an order reaches `READY`.
- **Zero Double Assignment**: An order is never assigned to more than one rider.
- **Capacity Safety**: A rider never holds more active orders than their configured capacity (default `2`).
- **Live Tracking & ETA**: Customers receive real-time rider coordinates, order status updates, and dynamically recalculated ETAs via SSE (or WebSocket).
- **Async Dispatch**: Dispatch runs in a background queue/worker, **never** inside the HTTP request/response lifecycle.

---

## 2. Tech Stack (Java / Spring Boot)
*(One deployable Spring Boot application with clear package/module boundaries, backed by PostgreSQL + Redis)*

| Component | Choice | Rationale |
| :--- | :--- | :--- |
| **Runtime / Framework** | **Java 21 + Spring Boot 3.x** (Spring Web, Spring Security, Spring Validation) | Virtual threads for high-concurrency I/O, native `SseEmitter` for live tracking, `@Scheduled` / `@Async` or Redis-backed workers |
| **Primary Database** | **PostgreSQL** (Spring Data JPA / JdbcTemplate + Flyway) | ACID transactions, `SELECT ... FOR UPDATE` / pessimistic locking for state machine & dispatch safety |
| **Location & Queue Store** | **Redis** (Spring Data Redis / Lettuce) | `GEOADD` / `GEOSEARCH` for sub-ms nearest-rider queries, TTL keys (`EX 60`) for 60s offline detection, Redis Streams/Lists for dispatch queue, Redis Pub/Sub (`RedisMessageListenerContainer`) for SSE fan-out |
| **OpenAPI Docs** | **springdoc-openapi** (`springdoc-openapi-starter-webmvc-ui`) | Auto-generates OpenAPI 3 spec and Swagger UI at `/docs` (`springdoc.swagger-ui.path=/docs`) |
| **Auth & Security** | **Spring Security + `jjwt`** (or Spring OAuth2 Resource Server) | Stateless JWT verification and `@PreAuthorize` / filter-based role guards |
| **AI Support** | **Spring AI** (or `RestClient` calling Gemini / OpenAI tool-calling API) + deterministic fallback | Grounded exclusively in live DB/Redis tool outputs; zero hallucinated statuses |
| **Testing** | **JUnit 5 + Spring Boot Test + Testcontainers** (Postgres + Redis) | Realistic concurrency & integration tests against real Postgres and Redis |

---

## 3. System Architecture

```
┌─────────────────┐      ┌──────────────────────────────────────────┐
│  Clients / Eval │─────▶│           HTTP API & Auth Layer          │
│  (Customer,     │      │  - Spring Security JWT & Role Guards   │
│   Restaurant,   │      │  - Jakarta Bean Validation (@Valid)    │
│   Rider, Admin) │      │  - Idempotency-Key & Webhook HMAC        │
└─────────────────┘      └──────┬──────────────────┬────────────────┘
                                │                  │
           ┌────────────────────▼───┐          ┌───▼────────────────────┐
           │     PostgreSQL         │          │         Redis          │
           │ - orders, order_events │          │ - GEO: riders:active   │
           │ - riders, restaurants  │          │ - TTL: rider:hb:<id>   │
           │ - offers, payments     │          │ - Queue: dispatch_jobs │
           │ - idempotency_keys     │          │ - PubSub: order:<id>   │
           └────────────────────────┘          └───────┬────────┬───────┘
                                                       │        │
                              ┌────────────────────────▼──┐   ┌─▼──────────────────┐
                              │   Async Dispatch Worker   │   │  Realtime Gateway  │
                              │ - Consumes READY orders   │   │  GET /orders/:id   │
                              │ - GEOSEARCH nearest rider │   │      /track (SSE)  │
                              │ - 30s offer timeout loop  │   └────────────────────┘
                              └───────────────────────────┘
```

### Module Boundaries (Single Deployable)
1. `auth/` — JWT issuance/verification, role middleware (`customer`, `restaurant`, `rider`, `admin`).
2. `orders/` — Order creation (idempotent), state machine transitions, cancellation rules.
3. `payments/` — Signed webhook verification (`X-Signature`), idempotent event processing, triggers `PLACED → ACCEPTED`.
4. `locations/` — High-frequency rider GPS ingestion (`POST /api/riders/:id/location`), Redis GEO + 60s heartbeat TTL.
5. `dispatch/` — Background worker + offer expiry reaper; atomic offer/accept locking.
6. `tracking/` — SSE stream (`GET /api/orders/:id/track`) fed by Redis Pub/Sub + Haversine/speed-based ETA calculation.
7. `support/` — `POST /api/support/ask` AI agent with read-only order/rider/timeline tools + ops delay classifier.
8. `eval/` — Test hooks (`POST /api/eval/actors`) gated by `ENABLE_EVAL_HOOKS=true`.

---

## 4. Data Model

### 4.1 `users` / Actors
- `id` (UUID or string), `role` (`customer | restaurant | rider | admin`), `name`, `created_at`
- **Restaurants**: `id`, `name`, `lat`, `lng`
- **Riders**: `id`, `capacity` (int, default `2`), `active_orders_count` (int, default `0`), `status` (`ONLINE | OFFLINE`), `last_seen_at`

### 4.2 `orders`
- `id` (UUID), `customer_id`, `restaurant_id`, `rider_id` (nullable)
- `status`: `PLACED | ACCEPTED | READY | PICKED_UP | DELIVERED | CANCELLED`
- `total` (numeric/integer cents — **must be present in Order JSON**)
- `items` (JSONB), `delivery_lat`, `delivery_lng`
- `payment_status`: `PENDING | PAID | FAILED`
- `idempotency_key` (unique per customer or global)
- `ready_at`, `picked_up_at`, `delivered_at`, `cancelled_at`, `created_at`, `updated_at`
- `version` (int, optimistic lock)

### 4.3 `dispatch_offers`
- `id` (`offer_id`, UUID), `order_id`, `rider_id`
- `status`: `PENDING | ACCEPTED | EXPIRED | REJECTED | SUPERSEDED`
- `expires_at` (`created_at + 30s`)
- `created_at`
- Constraint: At most one `PENDING` offer per `(order_id)` at a time (or partial unique index `WHERE status = 'PENDING'`).

### 4.4 `payment_events` & `idempotency_keys`
- `payment_events`: `event_id` (PK, from webhook `id`), `order_id`, `type`, `amount`, `processed_at`
- `idempotency_keys`: `key` (PK), `request_hash`, `response_status`, `response_body`, `created_at`

### 4.5 `order_events` (Audit & AI Support Timeline)
- `id`, `order_id`, `event_type` (e.g., `ORDER_PLACED`, `PAYMENT_SUCCEEDED`, `OFFER_SENT`, `OFFER_EXPIRED`, `RIDER_ASSIGNED`, `PICKED_UP`, `DELIVERED`, `CANCELLED`), `metadata` (JSONB), `created_at`

---

## 5. Mandatory Requirements & Exact Contracts

### M1. Auth, Validation & Error Format
- **Roles**: `customer`, `restaurant`, `rider`, `admin`.
- **Auth**: `Authorization: Bearer <JWT>` with claims `{ sub: actorId, role: "..." }`.
  - Enforce ownership/role checks on every endpoint (e.g., only `rider` matching `:id` or `admin` can post location / accept offer; only `restaurant` or `admin` can mark `ACCEPTED → READY`; only `customer` owning order or `admin` can view/track).
- **Consistent Error Format** (all 4xx/5xx responses):
  ```json
  {
    "error": {
      "code": "INVALID_STATE_TRANSITION",
      "message": "Cannot transition order from PLACED to READY",
      "details": {}
    }
  }
  ```

### M2. Order State Machine & Idempotency
- **Legal Transitions**:
  - `PLACED` → `ACCEPTED` (**only** via verified `payment.succeeded` webhook)
  - `PLACED` → `CANCELLED` (customer or admin)
  - `ACCEPTED` → `READY` (restaurant or admin)
  - `ACCEPTED` → `CANCELLED` (customer, restaurant, or admin)
  - `READY` → `PICKED_UP` (assigned rider or admin — requires `rider_id IS NOT NULL`)
  - `READY` → `CANCELLED` (admin or restaurant before pickup)
  - `PICKED_UP` → `DELIVERED` (assigned rider or admin)
  - `DELIVERED` / `CANCELLED` → *terminal (no further transitions; return `409 Conflict` or `400 Bad Request`)*
- **Idempotent Creation (`POST /api/orders`)**:
  - Requires `Idempotency-Key` header.
  - Same key + same payload → return stored `201`/`200` response with the same `order.id`.
  - Same key + different payload → return `409 Conflict` (`IDEMPOTENCY_KEY_REUSE`).

### M3. Rider Locations & Offline Detection
- `POST /api/riders/:id/location` with `{ "lat": number, "lng": number }`:
  - Upserts coordinates in Redis: `GEOADD riders:geo <lng> <lat> <rider_id>`.
  - Refreshes heartbeat key: `SET rider:hb:<rider_id> 1 EX 60`.
  - Marks rider `ONLINE` (if previously `OFFLINE`).
  - Publishes location update to Redis Pub/Sub channel for any active orders assigned to this rider (driving live tracking & ETA).
- **Offline Detection**:
  - If `rider:hb:<rider_id>` is missing/expired (>60s without ping), the rider is considered `OFFLINE` and excluded from dispatch (`GEOSEARCH` candidates filtered by active heartbeat, and stale members pruned).

### M4. Async Dispatch & Concurrency Safety
- **Trigger**: When order transitions `ACCEPTED → READY`, enqueue `{ order_id }` to the dispatch queue. Never dispatch synchronously inside the HTTP handler.
- **Dispatch Loop**:
  1. Pop `order_id` from queue. Verify order is still `READY` and `rider_id IS NULL`.
  2. Query Redis `GEOSEARCH riders:geo` around restaurant `(lat, lng)` (expanding radius e.g. `2km → 5km → 10km`).
  3. Filter candidates:
     - Heartbeat `rider:hb:<id>` exists (online within 60s).
     - `active_orders_count < capacity`.
     - Not already offered & expired/rejected for this order in the current wave (unless all riders exhausted, then retry after backoff).
  4. Atomically create `dispatch_offers` row (`status = 'PENDING'`, `expires_at = NOW() + 30s`).
  5. Schedule/track 30s timeout. If not accepted within 30s, mark offer `EXPIRED` and re-enqueue order for the next nearest eligible rider.
- **Accepting an Offer (`POST /api/riders/:id/offers/:offerId/accept`)**:
  - Execute inside a single **PostgreSQL Serializable / `READ COMMITTED` transaction with row locks**:
    1. Lock `dispatch_offers` row `WHERE id = :offerId AND rider_id = :id FOR UPDATE`.
       - If not found → `404`.
       - If `status !== 'PENDING'` or `expires_at < NOW()` → mark `EXPIRED` if needed and return `409 Conflict` (`OFFER_EXPIRED` or `OFFER_NOT_PENDING`).
    2. Lock `orders` row `WHERE id = offer.order_id FOR UPDATE`.
       - If `order.status !== 'READY'` or `order.rider_id IS NOT NULL` → mark offer `SUPERSEDED` and return `409 Conflict` (`ORDER_ALREADY_ASSIGNED`).
    3. Lock `riders` row `WHERE id = :id FOR UPDATE`.
       - If `active_orders_count >= capacity` → return `409 Conflict` (`RIDER_AT_CAPACITY`).
    4. Commit atomically:
       - `UPDATE dispatch_offers SET status = 'ACCEPTED' WHERE id = :offerId`
       - `UPDATE orders SET rider_id = :id, updated_at = NOW() WHERE id = offer.order_id`
       - `UPDATE riders SET active_orders_count = active_orders_count + 1 WHERE id = :id`
       - Insert `order_events` (`RIDER_ASSIGNED`).
- **Walkthrough Defense**:
  - *Double assignment*: Prevented by `FOR UPDATE` lock on `orders` + `rider_id IS NULL` check + at most one `PENDING` offer at a time.
  - *Accept after timeout*: Rejected with `409 Conflict` because `expires_at < NOW()` or reaper already transitioned the offer to `EXPIRED`.
  - *Capacity overflow*: Prevented by `FOR UPDATE` lock on `riders` + `active_orders_count < capacity` check inside the same transaction.

### M5. Live Tracking & ETA
- `GET /api/orders/:id/track` (SSE — `Content-Type: text/event-stream`):
  - Sends initial snapshot event on connect (`order_id`, `status`, `rider_location`, `eta_seconds`).
  - Streams real-time events whenever:
    - Order status changes (`ACCEPTED`, `READY`, `RIDER_ASSIGNED`, `PICKED_UP`, `DELIVERED`, `CANCELLED`).
    - Assigned rider sends a location ping (`POST /api/riders/:id/location`).
  - **ETA Calculation**:
    - Before `PICKED_UP`: `distance(rider → restaurant) + distance(restaurant → customer)` divided by average urban speed (e.g. `25 km/h` ≈ `6.94 m/s`) + prep buffer if not yet `READY`.
    - After `PICKED_UP`: `distance(rider → customer) / speed`.
    - `DELIVERED`: `eta_seconds = 0`.

### M6. Payment Webhook
- Endpoint: `POST /api/payments/webhook`
- **Raw Body Signature Verification**:
  - Parse header `X-Signature: t=<unix_seconds>,v1=<hex>`.
  - Reject if timestamp `t` is older/newer than tolerance (e.g. `±300s`) to prevent replay attacks → `401 Unauthorized`.
  - Compute `HMAC-SHA256(WEBHOOK_SECRET, "${t}.${rawBody}")` (where `WEBHOOK_SECRET=whsec_aiopen_r2_test` in deployment).
  - Compare using `MessageDigest.isEqual` (constant-time comparison) → `401 Unauthorized` on mismatch.
- **Idempotency & Transition**:
  - Insert `event_id` (`body.id`) into `payment_events` (`ON CONFLICT DO NOTHING`). If already processed, return `200 OK` immediately without side effects.
  - If `type === 'payment.succeeded'`: transition order `PLACED → ACCEPTED`, set `payment_status = 'PAID'`, record `order_events`.

### M7. AI Support (`POST /api/support/ask`)
- Request: `{ "order_id": "...", "question": "..." }` (auth: customer owning order or admin/ops).
- **Tool-Calling Architecture**:
  - LLM is given read-only tools:
    - `get_order_details(order_id)` → status, timestamps, restaurant, total, payment_status.
    - `get_order_timeline(order_id)` → chronological `order_events` (including `OFFER_EXPIRED` counts).
    - `get_rider_eta(order_id)` → current rider location, distance, computed ETA.
  - System prompt strictly forbids inventing statuses, ETAs, or facts not returned by tools.
- **Delay Classification (for Ops)**:
  - Response includes `delay_classification` enum derived from real data:
    - `NONE` (on track)
    - `PAYMENT_PENDING` (`PLACED`, awaiting payment)
    - `RESTAURANT_PREP_DELAY` (`ACCEPTED` for > N mins without `READY`)
    - `RIDER_DISPATCH_DELAY` (`READY`, `rider_id IS NULL`, multiple expired offers / no nearby riders)
    - `TRANSIT_DELAY` (`PICKED_UP`, elapsed > expected ETA)
    - `CANCELLED`

---

## 6. Required API & Test Hook Surface

| Method & Path | Auth Role | Purpose |
| :--- | :--- | :--- |
| `GET /docs` | Public | OpenAPI / Swagger documentation |
| `GET /health` | Public | Health check (DB + Redis ping) |
| `POST /api/eval/actors` | Public (when `ENABLE_EVAL_HOOKS=true`) | Seed `riders`, `restaurants`, `customers` near `{lat, lng}` with `rider_capacity`; return `{ riders: [{id, token, capacity}], restaurants: [{id, token}], customers: [{id, token}] }` |
| `POST /api/orders` | `customer` | Create order (requires `Idempotency-Key` header). Returns order JSON with `id`, `status`, `total`. |
| `GET /api/orders/:id` | `customer`, `restaurant`, `rider`, `admin` | Fetch order JSON (`id`, `status`, `total`, `rider_id`, etc.) |
| `POST /api/orders/:id/status` | `restaurant`, `rider`, `customer`, `admin` | Transition order status per M2 rules |
| `GET /api/orders/:id/track` | `customer`, `admin` | SSE stream of live rider location, status, and `eta_seconds` |
| `POST /api/riders/:id/location` | `rider`, `admin` | Ingest GPS ping `{ lat, lng }` |
| `GET /api/riders/:id/offers` | `rider`, `admin` | Returns `{ "offers": [{ "offer_id", "order_id" }] }` (active `PENDING` offers) |
| `POST /api/riders/:id/offers/:offerId/accept` | `rider`, `admin` | Atomically accept dispatch offer |
| `POST /api/payments/webhook` | HMAC Signature (`X-Signature`) | Verify signature, idempotently process `payment.succeeded` |
| `POST /api/support/ask` | `customer`, `admin` | Tool-grounded AI support answer + ops delay classification |

---

## 7. Testing, Simulation & Good-to-Have Goals

### G1. Integration Tests for Dispatch & Concurrency Races (JUnit 5 + Testcontainers)
- **Double-assignment race**: 2+ threads (`ExecutorService` + `CountDownLatch`) concurrently `POST /accept` on the same order/offer → exactly 1 succeeds (`200`), others receive `409`.
- **Capacity race**: Rider with `capacity = 2` receives 3 concurrent `accept` requests → max 2 succeed, 3rd returns `409`.
- **Expired offer race**: Rider accepts after 30s timeout → returns `409`.
- **Webhook security & idempotency**: Forged signature → `401`; stale timestamp → `401`; duplicate `event.id` → `200` with single transition.
- **State machine**: Illegal transitions (e.g. `PLACED → READY`, `DELIVERED → CANCELLED`) → `400`/`409`.

### G2. Load & Movement Simulator Script
- Standalone runner (`scripts/Simulate.java` or `scripts/simulate.py` using `HttpClient` / `asyncio`) that:
  1. Calls `POST /api/eval/actors` to spawn **100 riders** and restaurants/customers.
  2. Runs a 5-second location ping loop moving riders along coordinates.
  3. Creates **200–300 orders** over 2 minutes, signs & fires `payment.succeeded` webhooks, marks orders `READY`, polls `GET /api/riders/:id/offers`, and accepts offers.
  4. Asserts **0 double assignments**, **0 capacity violations**, and **100% orders dispatched**.

---

## 8. Bonus Features (Optional, +30 pts)
1. **Route Batching (2 orders per rider)**: When a rider has 1 active order (`active_orders_count = 1 < capacity`), score/match a second `READY` order whose restaurant and dropoff are within a small detour threshold of the rider's current route.
2. **Surge-Aware Assignment**: Track active `READY` orders vs. available online riders per geo-cell; prioritize longest-waiting orders and expose surge multiplier in order/dispatch metadata.
3. **Rate Limiting**: Redis-backed sliding-window rate limiter on public/auth endpoints (excluding high-frequency `location` pings or with generous per-rider limits).

---

## 9. Deployment & Submission Checklist
- [ ] **Public GitHub repository** created after brief unlock date.
- [ ] **Live deployment** accessible without manual intervention (stays up until Jan 31).
- [ ] Environment variables configured on live deployment:
  - `WEBHOOK_SECRET=whsec_aiopen_r2_test`
  - `ENABLE_EVAL_HOOKS=true`
  - `JWT_SECRET=...`
  - `DATABASE_URL=...`
  - `REDIS_URL=...`
  - `LLM_API_KEY=...` (for `/api/support/ask`)
- [ ] `/docs` serves valid OpenAPI spec.
- [ ] `README.md` documents architecture, SSE/WebSocket tracking format, local setup, and simulator usage.
