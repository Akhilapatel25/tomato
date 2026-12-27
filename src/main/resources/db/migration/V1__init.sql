-- Tomato Live Initial Schema

CREATE TABLE actors (
    id          VARCHAR(64) PRIMARY KEY,
    role        VARCHAR(20) NOT NULL CHECK (role IN ('customer', 'restaurant', 'rider', 'admin')),
    name        VARCHAR(120) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE restaurants (
    id          VARCHAR(64) PRIMARY KEY REFERENCES actors(id) ON DELETE CASCADE,
    name        VARCHAR(120) NOT NULL,
    lat         DOUBLE PRECISION NOT NULL,
    lng         DOUBLE PRECISION NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE riders (
    id                  VARCHAR(64) PRIMARY KEY REFERENCES actors(id) ON DELETE CASCADE,
    capacity            INTEGER NOT NULL DEFAULT 2 CHECK (capacity > 0),
    active_orders_count INTEGER NOT NULL DEFAULT 0 CHECK (active_orders_count >= 0),
    status              VARCHAR(16) NOT NULL DEFAULT 'OFFLINE' CHECK (status IN ('ONLINE', 'OFFLINE')),
    last_seen_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_rider_capacity CHECK (active_orders_count <= capacity)
);

CREATE TABLE orders (
    id              VARCHAR(64) PRIMARY KEY,
    customer_id     VARCHAR(64) NOT NULL REFERENCES actors(id),
    restaurant_id   VARCHAR(64) NOT NULL REFERENCES restaurants(id),
    rider_id        VARCHAR(64) REFERENCES riders(id),
    status          VARCHAR(20) NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    total           INTEGER NOT NULL CHECK (total >= 0),
    items           JSONB NOT NULL DEFAULT '[]'::jsonb,
    delivery_lat    DOUBLE PRECISION NOT NULL,
    delivery_lng    DOUBLE PRECISION NOT NULL,
    payment_status  VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING', 'PAID', 'FAILED')),
    idempotency_key VARCHAR(128) NOT NULL UNIQUE,
    ready_at        TIMESTAMPTZ,
    picked_up_at    TIMESTAMPTZ,
    delivered_at    TIMESTAMPTZ,
    cancelled_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    version         BIGINT NOT NULL DEFAULT 0
);

CREATE INDEX idx_orders_status ON orders(status);
CREATE INDEX idx_orders_customer ON orders(customer_id);
CREATE INDEX idx_orders_rider ON orders(rider_id);

CREATE TABLE dispatch_offers (
    id          VARCHAR(64) PRIMARY KEY,
    order_id    VARCHAR(64) NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id    VARCHAR(64) NOT NULL REFERENCES riders(id) ON DELETE CASCADE,
    status      VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'SUPERSEDED')),
    expires_at  TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- At most one active PENDING offer per order at any point in time
CREATE UNIQUE INDEX uq_dispatch_offers_pending_order
    ON dispatch_offers(order_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_dispatch_offers_rider_pending
    ON dispatch_offers(rider_id, status)
    WHERE status = 'PENDING';

CREATE INDEX idx_dispatch_offers_expiry
    ON dispatch_offers(expires_at)
    WHERE status = 'PENDING';

CREATE TABLE payment_events (
    event_id     VARCHAR(128) PRIMARY KEY,
    order_id     VARCHAR(64) NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    event_type   VARCHAR(64) NOT NULL,
    amount       INTEGER NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE idempotency_keys (
    key             VARCHAR(128) PRIMARY KEY,
    request_hash    VARCHAR(64) NOT NULL,
    response_status INTEGER NOT NULL,
    response_body   JSONB NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE order_events (
    id          BIGSERIAL PRIMARY KEY,
    order_id    VARCHAR(64) NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    event_type  VARCHAR(40) NOT NULL,
    metadata    JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_events_order_id ON order_events(order_id, created_at);
