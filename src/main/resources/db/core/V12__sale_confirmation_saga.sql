-- Tiền đã về nhưng vé do service khác bán (ADR-0016): đơn CONFIRMING và payment RECEIVED chờ inventory trả lời.
ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check CHECK (status IN ('PENDING', 'RESERVED', 'PAYMENT_PROCESSING', 'CONFIRMING',
    'PAID', 'TICKET_ISSUED', 'EXPIRED', 'CANCELLED', 'PAYMENT_FAILED', 'REFUNDED'));

ALTER TABLE payment DROP CONSTRAINT payment_status_check;
ALTER TABLE payment ADD CONSTRAINT payment_status_check
    CHECK (status IN ('INITIATED', 'RECEIVED', 'SUCCEEDED', 'FAILED', 'REFUND_PENDING', 'REFUNDED'));

-- Invariant #4: một đơn chỉ nhận tiền một lần, tính cả lúc đang chờ inventory
DROP INDEX payment_one_success_per_order;
CREATE UNIQUE INDEX payment_one_success_per_order ON payment (order_id) WHERE status IN ('RECEIVED', 'SUCCEEDED');

-- Outbox: relay xoá dòng sau khi Kafka xác nhận, nên bảng chỉ chứa lệnh chưa gửi và không cần published_at.
DROP INDEX outbox_unpublished_idx;
ALTER TABLE outbox_event DROP COLUMN published_at;
