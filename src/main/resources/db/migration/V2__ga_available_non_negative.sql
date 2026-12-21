-- P2 v2: DB tự chặn kho âm, là lưới an toàn cuối cùng nếu code trừ kho có bug.
-- Không thêm available <= total: dữ liệu v0 cũ có thể đã "phình" kho sau khi hold hết hạn.
-- v0 vẫn chạy được với ràng buộc này vì nó ghi giá trị tuyệt đối (đã kiểm tra >= 0 trong Java).
ALTER TABLE ga_inventory ADD CONSTRAINT ga_inventory_available_non_negative CHECK (available >= 0);
