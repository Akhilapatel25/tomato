# Step 2 Spec: Rider Locations & Async Dispatch (`M3`, `M4`)

## Scope
Implement high-frequency rider GPS ingestion with 60-second offline detection in Redis, the asynchronous dispatch worker queue, the 30-second offer timeout reaper, and concurrency-safe offer acceptance.

---

## 1. Rider Locations & Offline Detection (`M3`)
- **Packages**: `com.tomato.locations`
- **Redis Keys**:
  - `riders:geo` — Redis Geo set (`GEOADD riders:geo <lng> <lat> <rider_id>`)
  - `rider:hb:<rider_id>` — String key with `EX 60` (`SET rider:hb:<id> 1 EX 60`)
  - `rider:loc:<rider_id>` — Optional JSON/Hash caching latest `{lat, lng, updated_at}` for fast ETA reads
- **Endpoint**: `POST /api/riders/{id}/location` (Role: `rider` matching `{id}`, or `admin`)
  - Body: `{ "lat": 12.9716, "lng": 77.5946 }` (validated: `-90..90`, `-180..180`).
  - Operations:
    1. `GEOADD riders:geo <lng> <lat> <id>`
    2. `SET rider:hb:<id> "1" EX 60`
    3. Update `riders` table (`status = 'ONLINE'`, `last_seen_at = NOW()`) — can be debounced or lightweight single `UPDATE` by PK.
    4. Query any active orders (`status IN ('ACCEPTED', 'READY', 'PICKED_UP') AND rider_id = :id`) and publish location + recalculated ETA to Redis Pub/Sub channel `order:track:<orderId>`.
  - Response: `200 OK` `{ "status": "ok" }`.
- **Offline Sweep**:
  - Scheduled job every 15s checks `riders` where `status = 'ONLINE' AND last_seen_at < NOW() - INTERVAL '60 seconds'`, marks them `OFFLINE`, and removes them from `riders:geo` (`ZREM riders:geo <id>`).
  - Dispatch worker also verifies `EXISTS rider:hb:<id>` before offering, guaranteeing 60s offline accuracy even between sweeps.

---

## 2. Async Dispatch Worker & Queue (`M4`)
- **Packages**: `com.tomato.dispatch`
- **Redis Queue**:
  - `dispatch:queue` (Redis List via `LPUSH` / `BRPOP` or `RPOP` in a dedicated virtual-thread/executor loop)
  - `dispatch:retry` (Redis ZSET keyed by `retryAtEpochMs` for orders needing retry when no riders are available or after offer expiry)
- **Trigger**:
  - Only when an order transitions `ACCEPTED → READY` (via `afterCommit` hook), push `orderId` onto `dispatch:queue`.
- **Dispatch Algorithm**:
  1. Pop `orderId` from `dispatch:queue`.
  2. Load `order` and `restaurant`. If `order.status != READY` or `order.riderId != null`, skip.
  3. If a `PENDING` offer already exists for `orderId`, skip.
  4. Query Redis `GEOSEARCH riders:geo FROMLONLAT <restLng> <restLat> BYRADIUS <radiusKm> km ASC COUNT 25` (try `3 km`, then `8 km`, then `20 km`).
  5. Filter candidate `riderId`s:
     - `redis.hasKey("rider:hb:" + riderId)` is `true` (online within 60s).
     - Rider has `active_orders_count < capacity` in DB.
     - Rider has not already received an `EXPIRED` or `REJECTED` offer for this `orderId` in the last 60s (unless all nearby riders were already tried).
  6. Pick the nearest eligible rider and **atomically** insert `dispatch_offers`:
     - `id`: UUID
     - `order_id`: `orderId`
     - `rider_id`: `riderId`
     - `status`: `'PENDING'`
     - `expires_at`: `NOW() + 30 seconds`
     - Partial unique index `uq_dispatch_offers_pending_order` prevents duplicate `PENDING` offers for the same order.
     - Insert `order_events` (`OFFER_SENT`, `{ "rider_id": riderId, "offer_id": offerId }`).
  7. If no eligible rider is found, schedule `orderId` in `dispatch:retry` for `+3 seconds`.

---

## 3. 30-Second Offer Timeout Reaper
- **Scheduled Task** (`@Scheduled(fixedDelay = 1000)`):
  - Query `dispatch_offers` where `status = 'PENDING' AND expires_at <= NOW()` (`FOR UPDATE SKIP LOCKED`, batch size 100).
  - Update `status = 'EXPIRED'`.
  - Insert `order_events` (`OFFER_EXPIRED`).
  - Re-enqueue `order_id` to `dispatch:queue` so the next nearest rider is offered immediately.

---

## 4. Rider Offer Endpoints
- `GET /api/riders/{id}/offers` (Role: `rider` matching `{id}`, or `admin`)
  - Query `dispatch_offers` where `rider_id = :id AND status = 'PENDING' AND expires_at > NOW()`.
  - Response:
    ```json
    {
      "offers": [
        { "offer_id": "...", "order_id": "..." }
      ]
    }
    ```
- `POST /api/riders/{id}/offers/{offerId}/accept` (Role: `rider` matching `{id}`, or `admin`)
  - **Single `@Transactional` method with pessimistic row locks**:
    1. `SELECT * FROM dispatch_offers WHERE id = :offerId AND rider_id = :id FOR UPDATE`
       - Missing → `404 OFFER_NOT_FOUND`
       - `status != 'PENDING'` → `409 OFFER_NOT_PENDING`
       - `expires_at < NOW()` → set `status = 'EXPIRED'`, commit/return `409 OFFER_EXPIRED`
    2. `SELECT * FROM orders WHERE id = :orderId FOR UPDATE`
       - `status != 'READY'` or `rider_id IS NOT NULL` → set offer `SUPERSEDED`, return `409 ORDER_ALREADY_ASSIGNED`
    3. `SELECT * FROM riders WHERE id = :id FOR UPDATE`
       - `active_orders_count >= capacity` → return `409 RIDER_AT_CAPACITY`
    4. Update atomically:
       - `dispatch_offers.status = 'ACCEPTED'`
       - `orders.rider_id = :id`, `orders.updated_at = NOW()`
       - `riders.active_orders_count = active_orders_count + 1`
       - Insert `order_events` (`RIDER_ASSIGNED`)
    5. `afterCommit`: publish `RIDER_ASSIGNED` + initial ETA to Redis Pub/Sub `order:track:<orderId>`.
  - Response: `200 OK` with updated order/offer summary.
