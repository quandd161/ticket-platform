-- Service core chạy trên DB riêng: các bảng của nó, đúng như sau V10 của monolith (db/migration). Từ V11 hai bên chạy chung các
-- migration ở db/core. DeploymentTests so sánh hai schema.

CREATE EXTENSION IF NOT EXISTS btree_gist;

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

ALTER TABLE sale_phase ADD CONSTRAINT sale_phase_no_overlap
    EXCLUDE USING gist (performance_id WITH =, tstzrange(starts_at, ends_at) WITH &&);

ALTER TABLE sale_phase
    ADD COLUMN registration_ends_at TIMESTAMPTZ,  -- VERIFIED_FAN: hạn đăng ký, bốc thăm ngay sau đó
    ADD COLUMN winner_count INT CHECK (winner_count > 0),
    ADD COLUMN lottery_seed BYTEA,                -- giữ kín tới khi bốc thăm; sha256 của nó được công bố từ đầu
    ADD COLUMN drawn_at TIMESTAMPTZ,
    ADD CONSTRAINT sale_phase_presale_has_code CHECK (kind <> 'PRESALE' OR access_code_hash IS NOT NULL),
    ADD CONSTRAINT sale_phase_lottery_complete CHECK (kind <> 'VERIFIED_FAN'
        OR (registration_ends_at < starts_at AND winner_count IS NOT NULL AND lottery_seed IS NOT NULL));

-- Ai được mua trong đợt PRESALE (nhập đúng mã) và VERIFIED_FAN (trúng thăm)
CREATE TABLE sale_phase_access (
    sale_phase_id  BIGINT      NOT NULL REFERENCES sale_phase (id),
    user_id        BIGINT      NOT NULL,
    granted_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (sale_phase_id, user_id)
);

CREATE TABLE sale_phase_registration (
    sale_phase_id  BIGINT      NOT NULL REFERENCES sale_phase (id),
    user_id        BIGINT      NOT NULL,
    device_id      TEXT        NOT NULL,
    registered_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (sale_phase_id, user_id)
);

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
CREATE UNIQUE INDEX payment_one_success_per_order ON payment (order_id) WHERE status = 'SUCCEEDED';

CREATE TABLE payment_webhook_event (
    provider           TEXT        NOT NULL,
    provider_event_id  TEXT        NOT NULL,
    payload            JSONB       NOT NULL,
    received_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at       TIMESTAMPTZ,
    PRIMARY KEY (provider, provider_event_id)
);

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

-- Payment được ghi TRƯỚC khi gọi cổng, nên lúc đó chưa có mã giao dịch của cổng.
ALTER TABLE payment ALTER COLUMN provider_txn_id DROP NOT NULL;
ALTER TABLE payment ADD COLUMN currency CHAR(3) NOT NULL DEFAULT 'VND';
ALTER TABLE payment ADD COLUMN redirect_url TEXT;

-- REFUND_PENDING: tiền đã về nhưng không giữ được, chờ gọi cổng hoàn lại.
ALTER TABLE payment DROP CONSTRAINT payment_status_check;
ALTER TABLE payment ADD CONSTRAINT payment_status_check
    CHECK (status IN ('INITIATED', 'SUCCEEDED', 'FAILED', 'REFUND_PENDING', 'REFUNDED'));
ALTER TABLE payment ADD COLUMN refund_reason TEXT;

-- Mỗi đơn chỉ có một lần trả tiền đang mở: bấm "thanh toán" hai lần không tạo hai giao dịch.
CREATE UNIQUE INDEX payment_one_open_per_order ON payment (order_id) WHERE status = 'INITIATED';
CREATE INDEX payment_order_idx ON payment (order_id);
-- Cho job đối soát và job hoàn tiền
CREATE INDEX payment_unfinished_idx ON payment (status, created_at) WHERE status IN ('INITIATED', 'REFUND_PENDING');

-- Dữ liệu của CỔNG GIẢ LẬP, đóng vai hệ thống bên ngoài. Chỉ package payment.mockgateway được đụng vào.
-- Lưu DB thay vì RAM để app chết giữa chừng thì "ngân hàng" vẫn nhớ ai đã trả tiền.
CREATE TABLE mock_gateway_payment (
    txn_id        TEXT        PRIMARY KEY,
    merchant_ref  UUID        NOT NULL UNIQUE,
    amount        BIGINT      NOT NULL,
    currency      CHAR(3)     NOT NULL,
    status        TEXT        NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'REFUNDED')),
    expires_at    TIMESTAMPTZ NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Id bắt đầu từ 1 tỉ để không trùng các id tự chọn trong dev/load test (header X-User-Id)
CREATE TABLE user_account (
    id             BIGINT GENERATED ALWAYS AS IDENTITY (START WITH 1000000000) PRIMARY KEY,
    email          TEXT        NOT NULL UNIQUE CHECK (email = lower(email)),
    password_hash  TEXT        NOT NULL,
    role           TEXT        NOT NULL DEFAULT 'USER' CHECK (role IN ('USER', 'ADMIN')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
