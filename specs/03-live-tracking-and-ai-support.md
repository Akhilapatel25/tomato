# Step 3 Spec: Live Tracking & AI Support (`M5`, `M7`)

## Scope
Implement real-time SSE order tracking with live ETA updates (`M5`) and tool-grounded AI customer support with ops delay classification (`M7`).

---

## 1. Live Tracking & ETA (`M5`)
- **Packages**: `com.tomato.tracking`
- **Endpoint**: `GET /api/orders/{id}/track` (Role: `customer` owning order, or `admin`)
  - Produces: `text/event-stream` (`SseEmitter` with long timeout, e.g., `30 minutes`).
- **Subscription Lifecycle**:
  1. Validate order exists and caller is authorized (`order.customerId == callerId` or `admin`).
  2. Immediately send initial `snapshot` event containing:
     ```json
     {
       "event": "snapshot",
       "order_id": "...",
       "status": "READY",
       "rider_id": "...",
       "rider_location": { "lat": 12.971, "lng": 77.595 },
       "eta_seconds": 420,
       "timestamp": "2026-12-27T10:30:00Z"
     }
     ```
  3. Register `SseEmitter` in `TrackingRegistry` keyed by `orderId`, subscribed to Redis Pub/Sub pattern `order:track:*` via `RedisMessageListenerContainer`.
  4. On `onCompletion` / `onTimeout` / `onError`, remove emitter cleanly from `TrackingRegistry`.
  5. Optional heartbeat ping every 15s (`event: ping`) to keep proxies/load-balancers from closing idle SSE connections.
- **ETA Calculation (`EtaCalculator`)**:
  - Use Haversine distance (`meters`) + urban speed `6.94 m/s` (~25 km/h).
  - `PLACED` / `ACCEPTED` (no rider yet): `prepBufferSeconds (300s) + distance(restaurant → customer) / 6.94`.
  - `READY` (rider assigned, not picked up): `distance(rider → restaurant) / 6.94 + distance(restaurant → customer) / 6.94`.
  - `PICKED_UP`: `distance(rider → customer) / 6.94`.
  - `DELIVERED` / `CANCELLED`: `0`.

---

## 2. AI Support & Delay Classifier (`M7`)
- **Packages**: `com.tomato.support`
- **Endpoint**: `POST /api/support/ask` (Role: `customer` owning order, or `admin`)
- **Request**:
  ```json
  {
    "order_id": "...",
    "question": "Where is my order and why is it late?"
  }
  ```
- **Read-Only Tool Functions (`SupportToolsService`)**:
  1. `get_order_details(orderId)` → returns `status`, `payment_status`, `restaurant_name`, `total`, `created_at`, `ready_at`, `picked_up_at`, `delivered_at`, `rider_id`.
  2. `get_order_timeline(orderId)` → returns chronological `order_events` (`ORDER_PLACED`, `PAYMENT_SUCCEEDED`, `OFFER_SENT`, `OFFER_EXPIRED` count, `RIDER_ASSIGNED`, `PICKED_UP`, `DELIVERED`, `CANCELLED`).
  3. `get_rider_eta(orderId)` → returns current rider coordinates from Redis, remaining distance, and `eta_seconds`.
- **LLM Integration & Strict Grounding**:
  - If `tomato.ai.api-key` is configured, call the LLM API (e.g., Gemini `generateContent` with `functionDeclarations`) in a tool-call loop:
    - System instruction: *"You are Tomato Live support. Answer ONLY using facts returned by the provided tools. Never invent or guess an order status, rider location, or ETA."*
    - Execute requested tool calls against `SupportToolsService` and return tool outputs to the model until final answer.
  - **Deterministic Fallback** (when `LLM_API_KEY` is unset or external API fails):
    - Call the exact same `SupportToolsService` methods and format a clear, accurate response directly from the live DB/Redis state so tests and evals never fail due to missing API keys.
- **Ops Delay Classification (`DelayClassifier`)**:
  - Computed deterministically from live order & timeline data:
    - `CANCELLED` — order is `CANCELLED`.
    - `PAYMENT_PENDING` — `status == PLACED` (awaiting `payment.succeeded`).
    - `RESTAURANT_PREP_DELAY` — `status == ACCEPTED` and `NOW() - created_at > 15 min`.
    - `RIDER_DISPATCH_DELAY` — `status == READY`, `rider_id == null`, and (`OFFER_EXPIRED` count >= 2 or `NOW() - ready_at > 3 min`).
    - `TRANSIT_DELAY` — `status == PICKED_UP` and elapsed time since `picked_up_at` exceeds expected transit ETA + 5 min.
    - `NONE` — otherwise on track.
- **Response (`200 OK`)**:
  ```json
  {
    "order_id": "...",
    "answer": "Your order is currently READY and waiting for rider pickup...",
    "delay_classification": "RIDER_DISPATCH_DELAY",
    "tools_used": ["get_order_details", "get_order_timeline", "get_rider_eta"]
  }
  ```
