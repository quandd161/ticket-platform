-- Đối chiếu với sao kê của cổng thanh toán (ADR-0025)

CREATE TABLE statement_run (
    id            BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    from_at       TIMESTAMPTZ NOT NULL,
    to_at         TIMESTAMPTZ NOT NULL,
    status        TEXT        NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING', 'DONE', 'FAILED')),
    started_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    heartbeat_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at   TIMESTAMPTZ,
    transactions  BIGINT      NOT NULL DEFAULT 0,   -- số khoản cổng liệt kê, thu và chi
    other_cells   BIGINT      NOT NULL DEFAULT 0,   -- của cụm khác dùng chung tài khoản ở cổng: bỏ qua
    collected     BIGINT      NOT NULL DEFAULT 0,   -- tổng tiền cổng đã thu, gồm cả khoản đã hoàn
    refunded      BIGINT      NOT NULL DEFAULT 0,
    paid_out      BIGINT      NOT NULL DEFAULT 0,
    applied       INT         NOT NULL DEFAULT 0,   -- tiền đã về mà ta chưa ghi nhận: vừa tự ghi nhận
    issues        INT         NOT NULL DEFAULT 0,   -- số khoản lệch thấy trong lần này
    unverified    INT         NOT NULL DEFAULT 0    -- nghi vấn mà cổng không trả lời khi hỏi lại
);
-- Mỗi lúc một lần chạy: statement_line dùng chung
CREATE UNIQUE INDEX statement_run_one_at_a_time ON statement_run ((true)) WHERE status = 'RUNNING';

-- Bản sao kê của lần đang chạy, xoá khi bắt đầu lần sau. Mất cũng không sao nên không ghi WAL (và không sang vùng khác).
CREATE UNLOGGED TABLE statement_line (
    reference  UUID    PRIMARY KEY,
    amount     BIGINT  NOT NULL,
    currency   CHAR(3) NOT NULL,
    status     TEXT    NOT NULL
);

CREATE TABLE payment_issue (
    direction       TEXT        NOT NULL CHECK (direction IN ('IN', 'OUT')),  -- khách trả ta | ta chuyển cho người bán
    reference       UUID        NOT NULL,       -- payment.id | resale_order.id; có thể không tồn tại ở đây
    kind            TEXT        NOT NULL,
    order_id        UUID,
    our_status      TEXT,                       -- NULL = ta không biết khoản này
    our_amount      BIGINT,
    gateway_status  TEXT,                       -- NULL = cổng không có khoản này
    gateway_amount  BIGINT,
    currency        CHAR(3)     NOT NULL,
    found_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    checked_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at     TIMESTAMPTZ,
    resolution      TEXT        CHECK (resolution IN ('REFUNDED', 'GONE')),   -- người trực cho hoàn | hỏi lại thì đã khớp
    resolved_by     BIGINT,
    PRIMARY KEY (direction, reference),
    CHECK ((resolved_at IS NULL) = (resolution IS NULL))
);
CREATE INDEX payment_issue_open_idx ON payment_issue (found_at, reference) WHERE resolved_at IS NULL;

CREATE INDEX resale_payout_paid_idx ON resale_payout (updated_at) WHERE status = 'PAID';

-- Dữ liệu của CỔNG GIẢ LẬP (xem V6): sao kê liệt kê theo giờ tạo
CREATE INDEX mock_gateway_payment_statement_idx ON mock_gateway_payment (created_at, merchant_ref);
CREATE INDEX mock_gateway_payout_statement_idx ON mock_gateway_payout (created_at, merchant_ref);
