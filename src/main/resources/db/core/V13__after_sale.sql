-- P6: voucher, vé QR, soát vé, thông báo (ADR-0017 → 0019).

-- ========== promotion ==========
CREATE TABLE voucher (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code              TEXT        NOT NULL UNIQUE CHECK (code = upper(code)),
    performance_id    BIGINT,                 -- NULL = dùng cho mọi suất diễn
    percent_off       INT         CHECK (percent_off BETWEEN 1 AND 100),
    amount_off        BIGINT      CHECK (amount_off > 0),
    max_discount      BIGINT      CHECK (max_discount > 0),
    min_order_amount  BIGINT      NOT NULL DEFAULT 0 CHECK (min_order_amount >= 0),
    starts_at         TIMESTAMPTZ NOT NULL,
    ends_at           TIMESTAMPTZ NOT NULL,
    total             INT         NOT NULL CHECK (total > 0),
    remaining         INT         NOT NULL,
    CHECK (remaining BETWEEN 0 AND total),
    CHECK ((percent_off IS NULL) <> (amount_off IS NULL)),
    CHECK (ends_at > starts_at)
);

-- Mỗi đơn dùng tối đa một voucher; released_at khác NULL = đơn không thành, lượt dùng đã trả lại.
-- Cố ý không có FK tới voucher: mỗi lần chèn sẽ khoá KEY SHARE dòng voucher đang bị tranh nhau trừ lượt.
CREATE TABLE voucher_redemption (
    order_id     UUID        PRIMARY KEY,
    voucher_id   BIGINT      NOT NULL,
    user_id      BIGINT      NOT NULL,
    discount     BIGINT      NOT NULL CHECK (discount >= 0),
    redeemed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    released_at  TIMESTAMPTZ
);
CREATE UNIQUE INDEX voucher_once_per_user ON voucher_redemption (voucher_id, user_id) WHERE released_at IS NULL;

-- total_amount vẫn là số tiền phải trả, đã trừ phần này
ALTER TABLE orders ADD COLUMN discount_amount BIGINT NOT NULL DEFAULT 0 CHECK (discount_amount >= 0);

-- ========== ticketing ==========
-- Bảng phác từ V1, chưa từng có dữ liệu
DROP TABLE ticket;
CREATE TABLE ticket (
    id              UUID        PRIMARY KEY,
    order_id        UUID        NOT NULL,
    order_item_id   BIGINT      NOT NULL,
    serial          INT         NOT NULL,     -- 1..quantity trong dòng đơn
    user_id         BIGINT      NOT NULL,
    performance_id  BIGINT      NOT NULL,
    price_zone_id   BIGINT      NOT NULL,
    seat_id         BIGINT,
    qr              TEXT        NOT NULL,     -- nội dung mã QR, đã ký
    status          TEXT        NOT NULL DEFAULT 'ISSUED' CHECK (status IN ('ISSUED', 'CHECKED_IN', 'VOID')),
    issued_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    scan_id         UUID,                     -- lượt quét đã dùng vé này
    checked_in_at   TIMESTAMPTZ,
    checked_in_by   TEXT,
    UNIQUE (order_item_id, serial),           -- phát vé lặp lại không ra vé thừa
    CHECK ((status = 'CHECKED_IN') = (scan_id IS NOT NULL))
);
CREATE UNIQUE INDEX ticket_one_per_seat ON ticket (performance_id, seat_id) WHERE status <> 'VOID' AND seat_id IS NOT NULL;
CREATE INDEX ticket_order_idx ON ticket (order_id);
CREATE INDEX ticket_void_idx ON ticket (performance_id) WHERE status = 'VOID';

-- Máy quét offline đã cho vào, nhưng khi đồng bộ thì vé hoá ra đã dùng hoặc đã bị thu hồi
CREATE TABLE gate_incident (
    scan_id         UUID        PRIMARY KEY,
    ticket_id       UUID        NOT NULL,
    performance_id  BIGINT      NOT NULL,
    device          TEXT        NOT NULL,
    reason          TEXT        NOT NULL CHECK (reason IN ('ALREADY_USED', 'REVOKED')),
    scanned_at      TIMESTAMPTZ NOT NULL,
    recorded_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX gate_incident_performance_idx ON gate_incident (performance_id);

-- GATE: tài khoản của máy quét, chỉ gọi được /api/gate/**
ALTER TABLE user_account DROP CONSTRAINT user_account_role_check;
ALTER TABLE user_account ADD CONSTRAINT user_account_role_check CHECK (role IN ('USER', 'ADMIN', 'GATE'));

-- ========== notification ==========
CREATE TABLE notification (
    id          UUID        PRIMARY KEY,      -- cũng là khoá idempotency khi gọi nhà cung cấp
    user_id     BIGINT      NOT NULL,
    priority    SMALLINT    NOT NULL,         -- 0 = gửi trước
    dedup_key   TEXT        NOT NULL UNIQUE,
    subject     TEXT        NOT NULL,
    body        TEXT        NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'EXPIRED')),
    send_at     TIMESTAMPTZ NOT NULL,         -- lần gửi tiếp theo; đang gửi thì là lúc được phép gửi lại
    expires_at  TIMESTAMPTZ,                  -- sau mốc này gửi cũng vô ích
    attempts    INT         NOT NULL DEFAULT 0,
    last_error  TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at     TIMESTAMPTZ
);
CREATE INDEX notification_due_idx ON notification (priority, send_at) WHERE status = 'PENDING';

-- Người chờ vé được trả lại. Báo xong thì xoá.
CREATE TABLE restock_watch (
    performance_id  BIGINT      NOT NULL,
    user_id         BIGINT      NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (performance_id, user_id)
);
CREATE INDEX restock_watch_queue_idx ON restock_watch (performance_id, created_at);

-- Dữ liệu của NHÀ CUNG CẤP EMAIL GIẢ LẬP. Chỉ package notification.mockmail được đụng vào.
CREATE TABLE mock_mail (
    message_id   UUID        PRIMARY KEY,
    recipient    TEXT        NOT NULL,
    subject      TEXT        NOT NULL,
    body         TEXT        NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX mock_mail_recipient_idx ON mock_mail (recipient);
