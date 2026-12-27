# Architecture

## Diagram

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] -->|HTTPS + JWT| API[Spring Boot API]
    PG[Payment provider] -->|HMAC-signed webhook| API
    API --> DB[(PostgreSQL)]
    API -->|locations, heartbeat, queue| R[(Redis)]
    R --> W[Dispatch worker]
    W -->|PENDING offer, 30 s| DB
    X[Expiry reaper] --> DB
    X -->|re-queue| R
    R -->|Pub/Sub| SSE[Live tracking, SSE]
    SSE --> C
    API -.->|optional| G[Gemini API]
```

## Data model

| Table | Purpose |
|---|---|
| `actors` | Customers, restaurants, riders and admins |
| `restaurants` | Name and location |
| `riders` | Capacity, active order count, online status |
| `orders` | Status, rider, items, total, payment status, timestamps |
| `dispatch_offers` | Offers to riders, with status and expiry |
| `payment_events` | Processed webhook events (stops double processing) |
| `idempotency_keys` | Saved responses for repeated create requests |
| `order_events` | Order timeline |

Order statuses: `PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`.

## Dispatch flow

1. A `READY` order is added to a Redis queue.
2. The worker searches for riders within 3, 8, then 25 km of the restaurant, skipping those without a heartbeat.
3. It prefers an idle rider. A busy rider with spare capacity qualifies only if both pickups and both drop-offs are within 2 km.
4. It creates an offer that expires after 30 seconds.
5. Accepting locks the offer, order and rider rows (`SELECT ... FOR UPDATE`) and assigns in one transaction.

A partial unique index allows only one `PENDING` offer per order.

## Trade-offs and limitations

| Choice | Benefit | Cost |
|---|---|---|
| Rider locations in Redis | Fast writes and nearby search | Locations are temporary |
| Redis list as the queue | Simple | An order can be lost from the queue if the worker fails after taking it |
| One dispatch thread | Easy to reason about | Limits dispatch throughput |
| SSE for tracking | Simple one-way updates over HTTP | The client cannot send data on the same connection |
| Support answers have a rule-based fallback | Works without an AI key | Answers are less flexible |

The surge multiplier is recorded on the order timeline only; it does not change the price.

Automated tests cover dispatch concurrency, rider offline handling, order creation and payment webhooks. They do not cover live tracking or AI support.

## Next steps

- Re-queue `READY` orders that have no rider and no pending offer.
- Add tests for tracking and support.
