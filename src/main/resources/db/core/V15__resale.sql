-- Bán lại vé (ADR-0022).

-- ========== ticketing ==========
-- REISSUED: vé đã đổi chủ. Mã cũ chết như VOID, nhưng chỗ ngồi đó vẫn có một vé khác đang sống.
ALTER TABLE ticket DROP CONSTRAINT ticket_status_check;
ALTER TABLE ticket ADD CONSTRAINT ticket_status_check CHECK (status IN ('ISSUED', 'CHECKED_IN', 'VOID', 'REISSUED'));
-- Vé này thay cho vé nào. UNIQUE: một vé chỉ đổi chủ được một lần, sau đó người mới bán tiếp vé mới.
ALTER TABLE ticket ADD COLUMN replaces UUID CONSTRAINT ticket_replaced_once UNIQUE;

ALTER TABLE ticket DROP CONSTRAINT ticket_order_item_id_serial_key;
CREATE UNIQUE INDEX ticket_one_per_place ON ticket (order_item_id, serial) WHERE status <> 'REISSUED';
DROP INDEX ticket_one_per_seat;
CREATE UNIQUE INDEX ticket_one_per_seat ON ticket (performance_id, seat_id) WHERE status NOT IN ('VOID', 'REISSUED') AND seat_id IS NOT NULL;
DROP INDEX ticket_void_idx;
CREATE INDEX ticket_dead_idx ON ticket (performance_id) WHERE status IN ('VOID', 'REISSUED');
CREATE INDEX gate_incident_ticket_idx ON gate_incident (ticket_id);

-- ========== payment ==========
-- order_id trỏ tới đơn mua lần đầu (orders) hoặc đơn mua lại (resale_order)
ALTER TABLE payment ADD COLUMN kind TEXT NOT NULL DEFAULT 'ORDER' CHECK (kind IN ('ORDER', 'RESALE'));

-- Dữ liệu của CỔNG GIẢ LẬP (xem V6): tiền chuyển cho người bán
CREATE TABLE mock_gateway_payout (
    merchant_ref  UUID        PRIMARY KEY,
    user_id       BIGINT      NOT NULL,
    amount        BIGINT      NOT NULL,
    currency      CHAR(3)     NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ========== resale ==========
CREATE TABLE resale_listing (
    id              UUID        PRIMARY KEY,
    ticket_id       UUID        NOT NULL,
    seller_id       BIGINT      NOT NULL,
    performance_id  BIGINT      NOT NULL,
    price_zone_id   BIGINT      NOT NULL,
    seat_id         BIGINT,
    price           BIGINT      NOT NULL CHECK (price > 0),
    currency        CHAR(3)     NOT NULL,
    status          TEXT        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RESERVED', 'SOLD', 'CANCELLED')),
    closes_at       TIMESTAMPTZ NOT NULL,     -- sau giờ này không ai giữ được nữa
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX resale_one_listing_per_ticket ON resale_listing (ticket_id) WHERE status <> 'CANCELLED';
-- Xem chợ và lấy vé rẻ nhất
CREATE INDEX resale_market_idx ON resale_listing (performance_id, price_zone_id, price, id) WHERE status = 'ACTIVE';
CREATE INDEX resale_listing_seller_idx ON resale_listing (seller_id);

CREATE TABLE resale_order (
    id               UUID        PRIMARY KEY,
    listing_id       UUID        NOT NULL REFERENCES resale_listing (id),
    buyer_id         BIGINT      NOT NULL,
    performance_id   BIGINT      NOT NULL,
    price            BIGINT      NOT NULL CHECK (price > 0),
    currency         CHAR(3)     NOT NULL,
    status           TEXT        NOT NULL DEFAULT 'RESERVED' CHECK (status IN ('RESERVED', 'PAYING', 'PAID', 'EXPIRED', 'CANCELLED')),
    idempotency_key  TEXT        NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    new_ticket_id    UUID        UNIQUE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (buyer_id, idempotency_key),
    CHECK ((status = 'PAID') = (new_ticket_id IS NOT NULL))
);
-- Tin đăng có tối đa một người đang giữ hoặc đã mua
CREATE UNIQUE INDEX resale_one_buyer_per_listing ON resale_order (listing_id) WHERE status IN ('RESERVED', 'PAYING', 'PAID');
CREATE INDEX resale_order_open_idx ON resale_order (expires_at) WHERE status IN ('RESERVED', 'PAYING');

-- Số vé mua lại mỗi người đang giữ hoặc đã mua ở một suất diễn
CREATE TABLE resale_quota (
    user_id         BIGINT NOT NULL,
    performance_id  BIGINT NOT NULL,
    quantity        INT    NOT NULL CHECK (quantity >= 0),
    PRIMARY KEY (user_id, performance_id)
);

-- WITHHELD: mã cũ của người bán đã được dùng ở cổng, chờ ban tổ chức xem. APPROVED: ban tổ chức cho trả.
CREATE TABLE resale_payout (
    order_id    UUID        PRIMARY KEY REFERENCES resale_order (id),
    seller_id   BIGINT      NOT NULL,
    amount      BIGINT      NOT NULL CHECK (amount >= 0),   -- giá bán trừ phí
    currency    CHAR(3)     NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'WITHHELD', 'APPROVED', 'PAID')),
    due_at      TIMESTAMPTZ NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX resale_payout_unpaid_idx ON resale_payout (due_at) WHERE status IN ('PENDING', 'APPROVED');
