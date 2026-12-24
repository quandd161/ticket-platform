-- Vé đã bán được trả lại từng cái (ADR-0026). Dòng hold_item ở lại với số lượng 0 để còn biết hold này từng giữ gì.
ALTER TABLE hold_item DROP CONSTRAINT hold_item_quantity_check;
ALTER TABLE hold_item ADD CONSTRAINT hold_item_quantity_check CHECK (quantity >= 0);

-- Khử trùng: mỗi vé chỉ về kho một lần, dù lệnh đến bao nhiêu lần
CREATE TABLE returned_ticket (
    ticket_id    UUID        PRIMARY KEY,
    hold_id      UUID        NOT NULL,
    returned_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
