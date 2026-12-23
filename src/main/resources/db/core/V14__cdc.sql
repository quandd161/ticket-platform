-- P7: dashboard đọc thay đổi của core qua CDC (ADR-0020).

-- updated_at đổi mỗi lần đơn đổi trạng thái, nên không dùng được để xếp doanh thu theo phút
ALTER TABLE orders ADD COLUMN paid_at TIMESTAMPTZ;
UPDATE orders SET paid_at = updated_at WHERE status IN ('PAID', 'TICKET_ISSUED');

-- Debezium cập nhật dòng này đều đặn. Các DB khác trên cùng server vẫn ghi WAL, và slot chỉ nhả WAL khi chính DB này có thay đổi.
CREATE TABLE cdc_heartbeat (
    id  INT         PRIMARY KEY CHECK (id = 1),
    at  TIMESTAMPTZ NOT NULL
);
INSERT INTO cdc_heartbeat VALUES (1, now());
