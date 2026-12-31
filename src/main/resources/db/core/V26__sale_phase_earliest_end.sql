-- Giờ đóng sớm nhất mà đợt từng có kể từ lúc mở; NULL = chưa đổi lần nào (ADR-0009 mục 10).
-- v3 cần nó: bộ đếm vé của người mua trong Redis hết hạn theo giờ đóng tại lúc họ giữ vé, không theo giờ mới.
ALTER TABLE sale_phase ADD COLUMN earliest_end TIMESTAMPTZ;
