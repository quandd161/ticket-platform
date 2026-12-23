-- Giá động (ADR-0023).

-- Lịch sử giá, chỉ ghi thêm. Không có dòng nào = giá gốc ở price_zone.price. effective_at luôn ở tương lai lúc ghi, nên giá của một thời điểm đã qua
-- không bao giờ đổi và luôn tính lại được.
CREATE TABLE price_change (
    price_zone_id  BIGINT      NOT NULL REFERENCES price_zone (id),
    effective_at   TIMESTAMPTZ NOT NULL,
    price          BIGINT      NOT NULL CHECK (price >= 0),
    reason         TEXT        NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (price_zone_id, effective_at)
);

CREATE TABLE pricing_rule (
    price_zone_id     BIGINT      PRIMARY KEY REFERENCES price_zone (id),
    performance_id    BIGINT      NOT NULL,
    capacity          INT         NOT NULL CHECK (capacity > 0),
    min_price         BIGINT      NOT NULL CHECK (min_price > 0),
    max_price         BIGINT      NOT NULL,
    max_step_percent  INT         NOT NULL CHECK (max_step_percent BETWEEN 1 AND 50),
    interval_seconds  INT         NOT NULL CHECK (interval_seconds > 0),
    sell_out_by       TIMESTAMPTZ NOT NULL,
    last_run_at       TIMESTAMPTZ NOT NULL,     -- mốc đo tốc độ bán
    last_sold         BIGINT      NOT NULL,
    CHECK (max_price >= min_price)
);

-- Lúc giữ vé: giá của đơn tính theo giờ này, không theo giờ checkout. NULL = đơn trước V16
ALTER TABLE orders ADD COLUMN held_at TIMESTAMPTZ;
