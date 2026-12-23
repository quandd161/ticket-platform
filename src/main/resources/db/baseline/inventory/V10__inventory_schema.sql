-- Service inventory chạy trên DB riêng: các bảng của nó, đúng như sau V10 của monolith (db/migration). Từ V11 hai bên chạy chung các
-- migration ở db/inventory. DeploymentTests so sánh hai schema.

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

CREATE TABLE user_purchase (
    user_id        BIGINT NOT NULL,
    sale_phase_id  BIGINT NOT NULL,
    quantity       INT    NOT NULL CHECK (quantity >= 0),
    PRIMARY KEY (user_id, sale_phase_id)
);

ALTER TABLE ga_inventory ADD CONSTRAINT ga_inventory_available_non_negative CHECK (available >= 0);
CREATE TABLE ga_inventory_bucket (
    ga_inventory_id  BIGINT   NOT NULL REFERENCES ga_inventory (id),
    bucket_no        SMALLINT NOT NULL CHECK (bucket_no >= 0),
    available        INT      NOT NULL CHECK (available >= 0),
    PRIMARY KEY (ga_inventory_id, bucket_no)
);
ALTER TABLE hold_item ADD COLUMN bucket_no SMALLINT;
ALTER TABLE hold ADD COLUMN order_id UUID;
ALTER TABLE seat_inventory
    ADD COLUMN section_id  BIGINT NOT NULL,
    ADD COLUMN row_no      INT    NOT NULL,
    ADD COLUMN seat_number INT    NOT NULL;
