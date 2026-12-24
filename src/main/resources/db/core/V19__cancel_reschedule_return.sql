-- Huỷ, dời suất diễn và trả vé (ADR-0026)

-- ========== campaign ==========
-- Suất diễn có trong bảng này thì không còn đợt bán nào, kể cả đợt tạo sau.
CREATE TABLE sale_closed (
    performance_id  BIGINT      PRIMARY KEY,
    closed_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ========== payment ==========
-- Hoàn từng phần một khoản đã nhận (SUCCEEDED). Khoản không được nhận vẫn đi đường REFUND_PENDING, hoàn cả, không có dòng nào ở đây.
CREATE TABLE refund (
    id          UUID        PRIMARY KEY,     -- mã tham chiếu gửi sang cổng; hoàn một vé thì chính là id vé, nên mỗi vé hoàn tối đa một lần
    payment_id  UUID        NOT NULL REFERENCES payment (id),
    user_id     BIGINT      NOT NULL,        -- người nhận tiền
    amount      BIGINT      NOT NULL CHECK (amount > 0),
    reason      TEXT        NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    done_at     TIMESTAMPTZ
);
CREATE INDEX refund_payment_idx ON refund (payment_id);
CREATE INDEX refund_pending_idx ON refund (created_at, id) WHERE status = 'PENDING';

-- Tổng các dòng refund của payment này: đã ghi, và đã gửi xong. Cộng dưới lock dòng payment.
ALTER TABLE payment ADD COLUMN refund_requested BIGINT NOT NULL DEFAULT 0;
ALTER TABLE payment ADD COLUMN refunded BIGINT NOT NULL DEFAULT 0;
ALTER TABLE payment ADD CONSTRAINT payment_refund_within_amount
    CHECK (refunded >= 0 AND refunded <= refund_requested AND refund_requested <= amount);

ALTER TABLE statement_line ADD COLUMN refunded BIGINT NOT NULL DEFAULT 0;
ALTER TABLE payment_issue ADD COLUMN our_refunded BIGINT;
ALTER TABLE payment_issue ADD COLUMN gateway_refunded BIGINT;

-- Dữ liệu của CỔNG GIẢ LẬP (xem V6). REFUNDED = đã hoàn hết.
ALTER TABLE mock_gateway_payment ADD COLUMN refunded_amount BIGINT NOT NULL DEFAULT 0;
UPDATE mock_gateway_payment SET refunded_amount = amount WHERE status = 'REFUNDED';
ALTER TABLE mock_gateway_payment ADD CONSTRAINT mock_gateway_refund_within_amount CHECK (refunded_amount BETWEEN 0 AND amount);
CREATE TABLE mock_gateway_refund (
    refund_ref    UUID        PRIMARY KEY,
    merchant_ref  UUID        NOT NULL,
    amount        BIGINT      NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO mock_gateway_refund (refund_ref, merchant_ref, amount)
SELECT merchant_ref, merchant_ref, amount FROM mock_gateway_payment WHERE status = 'REFUNDED';

-- ========== order ==========
ALTER TABLE orders ADD COLUMN refunded_amount BIGINT NOT NULL DEFAULT 0 CHECK (refunded_amount >= 0);   -- tiền các vé đã trả lại
ALTER TABLE order_item ADD COLUMN returned INT NOT NULL DEFAULT 0;
ALTER TABLE order_item ADD CONSTRAINT order_item_returned_check CHECK (returned BETWEEN 0 AND quantity);

-- ========== resale ==========
-- REFUNDED: đã đổi chủ, rồi suất diễn bị huỷ
ALTER TABLE resale_order DROP CONSTRAINT resale_order_status_check;
ALTER TABLE resale_order ADD CONSTRAINT resale_order_status_check
    CHECK (status IN ('RESERVED', 'PAYING', 'PAID', 'EXPIRED', 'CANCELLED', 'REFUNDED'));
ALTER TABLE resale_order DROP CONSTRAINT resale_order_check;
ALTER TABLE resale_order ADD CONSTRAINT resale_order_check CHECK ((status IN ('PAID', 'REFUNDED')) = (new_ticket_id IS NOT NULL));
-- CANCELLED: suất diễn bị huỷ nên không ai phải trả người bán nữa, họ được hoàn tiền vé gốc
ALTER TABLE resale_payout DROP CONSTRAINT resale_payout_status_check;
ALTER TABLE resale_payout ADD CONSTRAINT resale_payout_status_check
    CHECK (status IN ('PENDING', 'WITHHELD', 'APPROVED', 'PAID', 'CANCELLED'));

-- ========== refund ==========
CREATE TABLE performance_change (
    id              BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    performance_id  BIGINT      NOT NULL,
    kind            TEXT        NOT NULL CHECK (kind IN ('CANCELLED', 'RESCHEDULED')),
    reason          TEXT        NOT NULL,
    old_starts_at   TIMESTAMPTZ NOT NULL,
    new_starts_at   TIMESTAMPTZ,
    made_by         BIGINT      NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL,
    done_at         TIMESTAMPTZ,             -- NULL = còn vé, tiền hoặc thư chưa xử lý
    CHECK ((kind = 'RESCHEDULED') = (new_starts_at IS NOT NULL))
);
CREATE UNIQUE INDEX performance_cancelled_once ON performance_change (performance_id) WHERE kind = 'CANCELLED';
CREATE INDEX performance_change_performance_idx ON performance_change (performance_id);
CREATE INDEX performance_change_open_idx ON performance_change (id) WHERE done_at IS NULL;

-- Trong lúc cửa sổ mở, ai giữ vé cũng trả lại được
CREATE TABLE refund_window (
    performance_id  BIGINT      PRIMARY KEY,
    closes_at       TIMESTAMPTZ NOT NULL,
    fee_percent     INT         NOT NULL CHECK (fee_percent BETWEEN 0 AND 100)
);

CREATE TABLE ticket_return (
    ticket_id        UUID        PRIMARY KEY,
    user_id          BIGINT      NOT NULL,
    performance_id   BIGINT      NOT NULL,
    hold_id          UUID        NOT NULL,
    seat_id          BIGINT,
    ga_inventory_id  BIGINT,
    amount           BIGINT      NOT NULL CHECK (amount >= 0),   -- 0 = vé miễn phí, không có dòng refund
    fee              BIGINT      NOT NULL CHECK (fee >= 0),
    currency         CHAR(3)     NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    restocked_at     TIMESTAMPTZ,            -- NULL = chưa trả về kho
    CHECK ((seat_id IS NULL) <> (ga_inventory_id IS NULL))
);
CREATE INDEX ticket_return_not_restocked_idx ON ticket_return (created_at) WHERE restocked_at IS NULL;
