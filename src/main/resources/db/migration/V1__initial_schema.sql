-- Schema P1 — xem docs/design/01-data-model.md
-- Không FK từ module khác vào bảng nóng của inventory (để tách service ở P5).

-- ========== catalog ==========
CREATE TABLE venue (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT        NOT NULL,
    city        TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE section (
    id        BIGSERIAL PRIMARY KEY,
    venue_id  BIGINT NOT NULL REFERENCES venue (id),
    code      TEXT   NOT NULL,
    name      TEXT   NOT NULL,
    kind      TEXT   NOT NULL CHECK (kind IN ('SEATED', 'GA')),
    capacity  INT    NOT NULL CHECK (capacity >= 0),
    UNIQUE (venue_id, code)
);

CREATE TABLE seat (
    id           BIGSERIAL PRIMARY KEY,
    section_id   BIGINT NOT NULL REFERENCES section (id),
    row_label    TEXT   NOT NULL,
    seat_number  INT    NOT NULL,
    x            INT    NOT NULL,
    y            INT    NOT NULL,
    UNIQUE (section_id, row_label, seat_number)
);

CREATE TABLE event (
    id           BIGSERIAL PRIMARY KEY,
    name         TEXT NOT NULL,
    description  TEXT,
    organizer    TEXT NOT NULL,
    status       TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'PUBLISHED', 'CANCELLED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE performance (
    id         BIGSERIAL PRIMARY KEY,
    event_id   BIGINT      NOT NULL REFERENCES event (id),
    venue_id   BIGINT      NOT NULL REFERENCES venue (id),
    starts_at  TIMESTAMPTZ NOT NULL,
    status     TEXT        NOT NULL DEFAULT 'SCHEDULED'
               CHECK (status IN ('SCHEDULED', 'ON_SALE', 'SOLD_OUT', 'ENDED', 'CANCELLED'))
);
CREATE INDEX ON performance (event_id);

CREATE TABLE price_zone (
    id              BIGSERIAL PRIMARY KEY,
    performance_id  BIGINT  NOT NULL REFERENCES performance (id),
    code            TEXT    NOT NULL,
    name            TEXT    NOT NULL,
    price           BIGINT  NOT NULL CHECK (price >= 0),
    currency        CHAR(3) NOT NULL DEFAULT 'VND',
    UNIQUE (performance_id, code)
);

-- ========== campaign ==========
CREATE TABLE sale_phase (
    id                BIGSERIAL PRIMARY KEY,
    performance_id    BIGINT      NOT NULL REFERENCES performance (id),
    kind              TEXT        NOT NULL CHECK (kind IN ('PRESALE', 'VERIFIED_FAN', 'GENERAL')),
    starts_at         TIMESTAMPTZ NOT NULL,
    ends_at           TIMESTAMPTZ NOT NULL,
    per_user_limit    INT         NOT NULL CHECK (per_user_limit > 0),
    access_code_hash  TEXT,
    CHECK (ends_at > starts_at)
);
CREATE INDEX ON sale_phase (performance_id);

CREATE TABLE user_purchase (
    user_id        BIGINT NOT NULL,
    sale_phase_id  BIGINT NOT NULL REFERENCES sale_phase (id),
    quantity       INT    NOT NULL CHECK (quantity >= 0),
    PRIMARY KEY (user_id, sale_phase_id)
);

-- ========== inventory ==========
CREATE TABLE seat_inventory (
    performance_id  BIGINT      NOT NULL,
    seat_id         BIGINT      NOT NULL,
    price_zone_id   BIGINT      NOT NULL,
    status          TEXT        NOT NULL DEFAULT 'AVAILABLE'
                    CHECK (status IN ('AVAILABLE', 'HELD', 'SOLD', 'BLOCKED')),
    hold_id         UUID,
    order_id        UUID,
    version         INT         NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (performance_id, seat_id),
    CHECK ((status = 'HELD') = (hold_id IS NOT NULL))
);
CREATE INDEX ON seat_inventory (hold_id) WHERE hold_id IS NOT NULL;

CREATE TABLE ga_inventory (
    id              BIGSERIAL PRIMARY KEY,
    performance_id  BIGINT NOT NULL,
    section_id      BIGINT NOT NULL,
    price_zone_id   BIGINT NOT NULL,
    total           INT    NOT NULL CHECK (total >= 0),
    -- Cố ý KHÔNG có CHECK (available >= 0) ở P1/v0 để tái hiện oversell. Thêm ở migration của v2.
    available       INT    NOT NULL,
    version         INT    NOT NULL DEFAULT 0,
    UNIQUE (performance_id, section_id)
);

CREATE TABLE hold (
    id               UUID        PRIMARY KEY,
    performance_id   BIGINT      NOT NULL,
    user_id          BIGINT      NOT NULL,
    sale_phase_id    BIGINT,
    status           TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'CONVERTED', 'EXPIRED', 'RELEASED')),
    idempotency_key  TEXT        NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, idempotency_key)
);
CREATE INDEX hold_active_expiry_idx ON hold (expires_at) WHERE status = 'ACTIVE';
CREATE INDEX ON hold (performance_id, status);

CREATE TABLE hold_item (
    id               BIGSERIAL PRIMARY KEY,
    hold_id          UUID   NOT NULL REFERENCES hold (id),
    seat_id          BIGINT,
    ga_inventory_id  BIGINT,
    quantity         INT    NOT NULL CHECK (quantity > 0),
    CHECK ((seat_id IS NULL) <> (ga_inventory_id IS NULL))
);
CREATE INDEX ON hold_item (hold_id);
CREATE INDEX ON hold_item (ga_inventory_id) WHERE ga_inventory_id IS NOT NULL;

-- ========== order ==========
CREATE TABLE orders (
    id               UUID        PRIMARY KEY,
    user_id          BIGINT      NOT NULL,
    performance_id   BIGINT      NOT NULL,
    sale_phase_id    BIGINT,
    hold_id          UUID        NOT NULL UNIQUE,
    status           TEXT        NOT NULL CHECK (status IN ('PENDING', 'RESERVED', 'PAYMENT_PROCESSING', 'PAID',
                                     'TICKET_ISSUED', 'EXPIRED', 'CANCELLED', 'PAYMENT_FAILED', 'REFUNDED')),
    total_amount     BIGINT      NOT NULL CHECK (total_amount >= 0),
    currency         CHAR(3)     NOT NULL DEFAULT 'VND',
    idempotency_key  TEXT        NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    version          INT         NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, idempotency_key)
);
CREATE INDEX ON orders (status, expires_at);

CREATE TABLE order_item (
    id               BIGSERIAL PRIMARY KEY,
    order_id         UUID   NOT NULL REFERENCES orders (id),
    seat_id          BIGINT,
    ga_inventory_id  BIGINT,
    price_zone_id    BIGINT NOT NULL,
    unit_price       BIGINT NOT NULL CHECK (unit_price >= 0),
    quantity         INT    NOT NULL CHECK (quantity > 0)
);
CREATE INDEX ON order_item (order_id);

-- ========== payment ==========
CREATE TABLE payment (
    id               UUID        PRIMARY KEY,
    order_id         UUID        NOT NULL,
    provider         TEXT        NOT NULL,
    provider_txn_id  TEXT        NOT NULL,
    amount           BIGINT      NOT NULL CHECK (amount >= 0),
    status           TEXT        NOT NULL CHECK (status IN ('INITIATED', 'SUCCEEDED', 'FAILED', 'REFUNDED')),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (provider, provider_txn_id)
);
-- Invariant #4: một đơn chỉ có một payment thành công
CREATE UNIQUE INDEX payment_one_success_per_order ON payment (order_id) WHERE status = 'SUCCEEDED';

CREATE TABLE payment_webhook_event (
    provider           TEXT        NOT NULL,
    provider_event_id  TEXT        NOT NULL,
    payload            JSONB       NOT NULL,
    received_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at       TIMESTAMPTZ,
    PRIMARY KEY (provider, provider_event_id)
);

-- ========== ticketing (P6) ==========
CREATE TABLE ticket (
    id              UUID   PRIMARY KEY,
    order_item_id   BIGINT NOT NULL,
    performance_id  BIGINT NOT NULL,
    seat_id         BIGINT,
    code            TEXT   NOT NULL UNIQUE,
    signature       TEXT   NOT NULL,
    status          TEXT   NOT NULL CHECK (status IN ('ISSUED', 'CHECKED_IN', 'VOID'))
);
CREATE UNIQUE INDEX ticket_one_per_seat ON ticket (performance_id, seat_id)
    WHERE status <> 'VOID' AND seat_id IS NOT NULL;

-- ========== shared ==========
CREATE TABLE outbox_event (
    id              UUID        PRIMARY KEY,
    aggregate_type  TEXT        NOT NULL,
    aggregate_id    TEXT        NOT NULL,
    event_type      TEXT        NOT NULL,
    payload         JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at    TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished_idx ON outbox_event (created_at) WHERE published_at IS NULL;
