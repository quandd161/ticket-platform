-- Vị trí ghế, chép từ catalog lúc tạo suất diễn: inventory tự chọn được ghế liền nhau mà không đọc bảng của module khác.
-- Vị trí không đổi sau khi tạo, nên bản chép không bị lệch.
ALTER TABLE seat_inventory
    ADD COLUMN section_id  BIGINT,
    ADD COLUMN row_no      INT,   -- thứ tự hàng trong khu, 1 = gần sân khấu nhất
    ADD COLUMN seat_number INT;

UPDATE seat_inventory si SET section_id = p.section_id, row_no = p.row_no, seat_number = p.seat_number
FROM (SELECT id, section_id, dense_rank() OVER (PARTITION BY section_id ORDER BY y) AS row_no, seat_number FROM seat) p
WHERE p.id = si.seat_id;

ALTER TABLE seat_inventory
    ALTER COLUMN section_id SET NOT NULL,
    ALTER COLUMN row_no SET NOT NULL,
    ALTER COLUMN seat_number SET NOT NULL;
