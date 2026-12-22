-- Hold đã vào checkout: id đơn được giữ chỗ ngay trên hold. Khác NULL → user không huỷ thẳng hold được nữa, phải huỷ đơn.
-- Không có FK sang orders: khác module, và ở v3 đơn có thể được ghi trước khi hold tới DB.
ALTER TABLE hold ADD COLUMN order_id UUID;
