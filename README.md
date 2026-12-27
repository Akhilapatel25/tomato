# Tomato Live — Order Dispatch & Live Tracking Backend

A **Java 17 + Spring Boot 3.4** backend for real-time food delivery dispatch, high-frequency rider location ingestion, live SSE order tracking with ETA, HMAC-signed payment webhooks, and tool-grounded AI support.

---

## Architecture

- **HTTP API & Auth (`com.tomato.auth`, `orders`, `payments`)**: Stateless JWT authentication (`customer`, `restaurant`, `rider`, `admin`), Jakarta Bean Validation, consistent `ApiErrorResponse` format, idempotent order creation (`Idempotency-Key`), and raw-body HMAC-SHA256 webhook verification.
- **Location Store (`com.tomato.locations`)**: Rider GPS pings every 5s stored in Redis `GEOADD riders:geo` with a 60s TTL heartbeat key (`rider:hb:<id>`). Silent riders (>60s) are swept to `OFFLINE` and excluded from dispatch.
- **Async Dispatch Worker (`com.tomato.dispatch`)**: `ACCEPTED → READY` enqueues `order_id` to Redis `dispatch:queue` after DB commit (never inside the HTTP request). A background worker queries `GEOSEARCH`, filters by online heartbeat + capacity (plus 2-order route batching), and creates a 30s `PENDING` offer. A scheduled reaper (`FOR UPDATE SKIP LOCKED`) expires timed-out offers and re-enqueues the order.
- **Realtime Tracking (`com.tomato.tracking`)**: `GET /api/orders/:id/track` streams Server-Sent Events (`SseEmitter`) backed by Redis Pub/Sub (`order:track:*`) with Haversine-based live ETA recalculation.
- **AI Support (`com.tomato.support`)**: `POST /api/support/ask` answers customer questions strictly from read-only tool calls (`get_order_details`, `get_order_timeline`, `get_rider_eta`) and returns deterministic ops `delay_classification`.

---

## Walkthrough Q&A

1. **How is double assignment prevented?**
   - **DB Partial Unique Index**: `uq_dispatch_offers_pending_order` on `dispatch_offers(order_id) WHERE status = 'PENDING'` ensures at most one active offer per order.
   - **Pessimistic Row Locks**: `POST /api/riders/:id/offers/:offerId/accept` runs inside `@Transactional` and acquires `SELECT ... FOR UPDATE` on `dispatch_offers`, `orders`, and `riders`, verifying `order.status == READY`, `order.rider_id IS NULL`, and `active_orders_count < capacity` before committing atomically.
2. **What happens when a rider accepts after the 30s timeout?**
   - Inside `acceptOffer`, if `expires_at < NOW()` (or if `OfferExpiryReaper` already marked it `EXPIRED`), the request is rejected with `409 Conflict` (`OFFER_EXPIRED` / `OFFER_NOT_PENDING`) and the order is re-queued for the next nearest rider.
3. **How do location writes scale?**
   - High-frequency pings (`POST /api/riders/:id/location`) execute O(log N) Redis `GEOADD` + O(1) `SET EX 60` in memory and publish to Redis Pub/Sub only for active orders assigned to that rider.

---

## API & SSE Contract

OpenAPI / Swagger UI is available at **`/docs`** (and `/v3/api-docs`).

| Endpoint | Role | Description |
| :--- | :--- | :--- |
| `GET /health` | Public | PostgreSQL & Redis health check |
| `GET /docs` | Public | Swagger UI / OpenAPI docs |
| `POST /api/eval/actors` | Public (`ENABLE_EVAL_HOOKS=true`) | Seed riders, restaurants, customers + JWTs |
| `POST /api/orders` | `customer` | Create order (`Idempotency-Key` required) |
| `GET /api/orders/:id` | Owner / `admin` | Get order (`id`, `status`, `total`, ...) |
| `POST /api/orders/:id/status` | Role-guarded | Legal state transitions |
| `GET /api/orders/:id/track` | `customer` / `admin` | SSE stream (`snapshot`, `update`, `ping`) |
| `POST /api/riders/:id/location` | `rider` / `admin` | Ingest `{lat, lng}` ping |
| `GET /api/riders/:id/offers` | `rider` / `admin` | List active `PENDING` offers |
| `POST /api/riders/:id/offers/:offerId/accept` | `rider` / `admin` | Atomically accept offer |
| `POST /api/payments/webhook` | `X-Signature` HMAC | Verify signature & transition `PLACED → ACCEPTED` |
| `POST /api/support/ask` | `customer` / `admin` | Tool-grounded AI answer + `delay_classification` |

### SSE Event Format (`GET /api/orders/:id/track`)
- `event: snapshot` / `event: update`
  ```json
  {
    "event": "location_update",
    "order_id": "ord_...",
    "status": "PICKED_UP",
    "rider_id": "rider_...",
    "rider_location": { "lat": 12.9716, "lng": 77.5946 },
    "eta_seconds": 360,
    "timestamp": "2026-12-27T10:30:00Z"
  }
  ```

---

## Local Setup & Testing

```bash
# 1. Start PostgreSQL and Redis
docker compose up -d

# 2. Run Spring Boot app (using Dockerized Maven if mvn is not installed locally)
docker run --rm -v "$(pwd)":/app -v "$HOME/.m2":/root/.m2 -w /app \
  --network host maven:3.9-eclipse-temurin-17 mvn spring-boot:run

# 3. Run concurrency & integration tests
docker run --rm -v "$(pwd)":/app -v "$HOME/.m2":/root/.m2 \
  -v /var/run/docker.sock:/var/run/docker.sock -w /app \
  maven:3.9-eclipse-temurin-17 mvn test

# 4. Run 100-rider / 250-order simulator
python3 scripts/simulate.py --base-url http://localhost:8080 --orders 250 --riders 100
```

## Setup & Testing on Windows (PowerShell)

Requirements: Git and Docker Desktop (with WSL 2). Java, Maven and Python are not needed.

```powershell
# 1. Start PostgreSQL and Redis
docker compose up -d

# 2. Build and run the app (keep this window open)
docker build -t tomato .
docker run --rm --network tomato_default -p 8080:8080 -e DATABASE_URL=jdbc:postgresql://postgres:5432/tomato -e REDIS_HOST=redis -e RATE_LIMIT_ENABLED=false tomato
```

Check http://localhost:8080/health and http://localhost:8080/docs

In a second PowerShell window, from the project folder:

```powershell
# 3. Run tests
docker run --rm -v "${PWD}:/app" -v /var/run/docker.sock:/var/run/docker.sock -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w /app maven:3.9-eclipse-temurin-17 mvn test "-Dapi.version=1.44"

# 4. Run the simulator (app must be running)
$app = docker ps -q --filter ancestor=tomato
docker run --rm --network "container:$app" -v "${PWD}:/app" -w /app python:3.12-slim python -u scripts/simulate.py --base-url http://localhost:8080
```

### Results on Windows
- Tests: 6 run, 0 failures, 0 errors
- Simulator: 250/250 orders delivered, 0 double assignments

## Test Logins

No hardcoded test passwords are provided. Generate temporary customer, restaurant, and rider authentication tokens by calling:

`POST /api/eval/actors`

Refer to the Swagger documentation at `/docs` for request details.

## Feature Status

**Implemented and covered by automated tests**
- Order creation
- Payment webhook handling
- Dispatch concurrency
- Rider offline handling

**Implemented but not yet covered by automated tests**
- Live order tracking
- AI support (uses rule-based responses by default; Gemini integration is available when an API key is configured)

## AI Usage Log

**Tools Used**
- ChatGPT
- Claude

**AI Assistance**
- Used AI tools for development guidance, debugging, test setup, deployment instructions, and technical documentation.
- Claude helped diagnose and resolve a test setup issue and assisted with deployment steps and the initial draft of `ARCHITECTURE.md`.
- ChatGPT assisted with code explanations, implementation guidance, and troubleshooting.

**My Contributions**
- Reviewed and worked on the application implementation.
- Ran the application build, automated tests, and simulator.
- Applied the test setup fix and verified the application.
- Configured and deployed the backend on Render.
- Reviewed the API functionality and deployment configuration.

**External Contributions**
- No third-party code contributions are claimed as part of my implementation.
