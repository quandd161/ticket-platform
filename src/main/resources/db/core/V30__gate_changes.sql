-- Máy quét chỉ tải những vé mới hết dùng được kể từ lần hỏi trước (ADR-0034 mục 10).
-- closed_in: transaction đã đưa vé ra khỏi ISSUED (vào cửa, thu hồi, đổi chủ). Không dùng checked_in_at làm mốc được:
-- lượt quét offline gửi về sau mang giờ cũ. NULL = vé còn dùng được, hoặc đã hết trước V30.
ALTER TABLE ticket ADD COLUMN closed_in XID8;

-- Trigger, để không câu UPDATE nào quên ghi: quên thì máy quét cho vé chết vào cửa mà không ai thấy lỗi gì.
CREATE FUNCTION ticket_closed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.closed_in := pg_current_xact_id();
    RETURN NEW;
END $$;
CREATE TRIGGER ticket_closed BEFORE UPDATE OF status ON ticket
    FOR EACH ROW WHEN (OLD.status = 'ISSUED' AND NEW.status <> 'ISSUED') EXECUTE FUNCTION ticket_closed();

DROP INDEX ticket_dead_idx;
CREATE INDEX ticket_closed_idx ON ticket (performance_id, closed_in) WHERE status <> 'ISSUED';
