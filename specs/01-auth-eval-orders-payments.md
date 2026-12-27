# Step 1 Spec: Auth, Eval Hook, Orders & Payments (`M1`, `M2`, `M6`)

## Scope
Implement authentication & role guards, the automated evaluation actor-seeding hook, the idempotent order lifecycle & state machine, and the HMAC-signed payment webhook.

---

## 1. JWT Authentication & Role Guards (`M1`)
- **Packages**: `com.tomato.auth`
- **Claims**:
  - `sub`: `actorId` (string)
  - `role`: `customer | restaurant | rider | admin`
  - `iat`, `exp` (configurable via `tomato.jwt.expiration-seconds`, default `86400`)
- **Components**:
  - `JwtService`: `generateToken(actorId, role)` and `parseAndValidate(token)` using `jjwt` (`HS256` with `tomato.jwt.secret`).
  - `JwtAuthenticationFilter` (`OncePerRequestFilter`): extracts `Authorization: Bearer <token>`, sets `SecurityContextHolder` with `SimpleGrantedAuthority("ROLE_" + role.toUpperCase())` and principal `AuthPrincipal(actorId, role)`.
  - `SecurityConfig`: registers `JwtAuthenticationFilter` before `UsernamePasswordAuthenticationFilter`; returns `401` JSON `ApiErrorResponse` on missing/invalid JWT and `403` JSON `ApiErrorResponse` on role mismatch.

---

## 2. Eval Hook (`POST /api/eval/actors`)
- **Packages**: `com.tomato.eval`
- **Guard**: Enabled only when `tomato.eval.enabled=true` (`ENABLE_EVAL_HOOKS=true`). Return `404` if disabled.
- **Request**:
  ```json
  {
    "riders": 10,
    "restaurants": 3,
    "customers": 5,
    "near": { "lat": 12.9716, "lng": 77.5946 },
    "rider_capacity": 2
  }
  ```
- **Behavior**:
  - Generate unique IDs (e.g., `rider_<uuid>`, `rest_<uuid>`, `cust_<uuid>`).
  - Insert into `actors`, `restaurants` (with jittered coordinates around `near` within ~1–2 km), and `riders` (with `capacity = rider_capacity`, `status = 'ONLINE'` or initial `OFFLINE` until location ping — note: also seed initial Redis `GEOADD` + `rider:hb:<id>` only when they ping, or allow immediate readiness if `near` is used).
  - Mint JWT tokens for every created actor via `JwtService`.
- **Response (`200 OK`)**:
  ```json
  {
    "riders": [{ "id": "...", "token": "...", "capacity": 2 }],
    "restaurants": [{ "id": "...", "token": "..." }],
    "customers": [{ "id": "...", "token": "..." }]
  }
  ```

---

## 3. Orders & State Machine (`M2`)
- **Packages**: `com.tomato.orders`
- **Required Endpoints**:
  1. `POST /api/orders` (Role: `customer` or `admin`)
     - Header: `Idempotency-Key` (required; `400 MISSING_HEADER` if absent).
     - Body: `{ "restaurant_id": "...", "items": [...], "total": 450, "delivery_lat": 12.97, "delivery_lng": 77.59 }`
     - **Idempotency Logic** (inside DB transaction):
       - Compute SHA-256 `request_hash` of canonical request body + `customer_id`.
       - Look up `idempotency_keys` by `key`:
         - If found and `request_hash` matches → return stored `response_status` and `response_body`.
         - If found and `request_hash` differs → throw `409 Conflict` (`IDEMPOTENCY_KEY_REUSE`).
       - Otherwise: verify `restaurant_id` exists, create `orders` row (`status = 'PLACED'`, `payment_status = 'PENDING'`), insert `order_events` (`ORDER_PLACED`), store `idempotency_keys`, return `201 Created` with Order JSON (`id`, `status`, `total`, `customer_id`, `restaurant_id`, `rider_id`, `payment_status`, `created_at`).
  2. `GET /api/orders/{id}` (Role: `customer`, `restaurant`, `rider`, `admin`)
     - Ownership check: `customer` must own `order.customerId`, `restaurant` must own `order.restaurantId`, `rider` must be assigned `order.riderId`, `admin` can view any.
     - Returns Order JSON (`id`, `status`, `total`, ...).
  3. `POST /api/orders/{id}/status` (Role: `restaurant`, `rider`, `customer`, `admin`)
     - Body: `{ "status": "READY" }` (or `PICKED_UP`, `DELIVERED`, `CANCELLED`).
     - **Legal State Transitions**:
       - `PLACED → CANCELLED` (`customer`, `admin`)
       - `ACCEPTED → READY` (`restaurant`, `admin`) → **enqueues `{order_id}` to Redis dispatch queue** after DB commit (`TransactionSynchronizationManager.registerSynchronization` / `afterCommit`) + publishes SSE event.
       - `ACCEPTED → CANCELLED` (`customer`, `restaurant`, `admin`)
       - `READY → PICKED_UP` (`rider` assigned to order, `admin`) — requires `rider_id != null`.
       - `READY → CANCELLED` (`restaurant`, `admin`) — also marks any `PENDING` offer `SUPERSEDED`.
       - `PICKED_UP → DELIVERED` (`rider` assigned to order, `admin`) — atomically decrements `riders.active_orders_count` (`GREATEST(active_orders_count - 1, 0)`).
     - Any other transition (including `PLACED → ACCEPTED` via HTTP, or transitions out of `DELIVERED`/`CANCELLED`) → `409 Conflict` (`INVALID_STATE_TRANSITION`).

---

## 4. Payment Webhook (`M6`)
- **Packages**: `com.tomato.payments`
- **Endpoint**: `POST /api/payments/webhook` (Public, authenticated via `X-Signature`)
- **Signature Verification**:
  - Read raw request bytes (`byte[]` / raw `String` before Jackson deserialization).
  - Parse `X-Signature: t=<unix_seconds>,v1=<hex>`. Missing/malformed → `401 Unauthorized` (`INVALID_SIGNATURE`).
  - Check `Math.abs(Instant.now().getEpochSecond() - t) <= toleranceSeconds` (300s). Stale/future → `401 Unauthorized` (`STALE_WEBHOOK_TIMESTAMP`).
  - Compute `HMAC-SHA256(webhookSecret, t + "." + rawBody)` as lowercase hex.
  - Compare with `MessageDigest.isEqual(expectedBytes, actualBytes)`. Mismatch → `401 Unauthorized` (`INVALID_SIGNATURE`).
- **Idempotency & Order Acceptance**:
  - Parse JSON: `{ "id": "...", "type": "payment.succeeded", "data": { "order_id": "...", "amount": 450 } }`.
  - Attempt `INSERT INTO payment_events (event_id, order_id, event_type, amount) VALUES (...) ON CONFLICT (event_id) DO NOTHING`.
  - If `rowsAffected == 0` → already processed; return `200 OK` `{ "status": "already_processed" }`.
  - If `type == "payment.succeeded"`:
    - Lock order `FOR UPDATE`. If `status == PLACED`: update `status = 'ACCEPTED'`, `payment_status = 'PAID'`, `updated_at = NOW()`.
    - Insert `order_events` (`PAYMENT_SUCCEEDED`).
    - Publish `ACCEPTED` event to Redis Pub/Sub for SSE tracking.
