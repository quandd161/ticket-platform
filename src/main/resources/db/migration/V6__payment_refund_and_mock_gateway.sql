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
