-- Bộ đếm vé mỗi user chuyển từ campaign sang inventory (ADR-0016): giới hạn chép vào từng dòng, không còn đọc hay trỏ khoá
-- ngoại sang sale_phase.
ALTER TABLE user_purchase ADD COLUMN per_user_limit INT CHECK (per_user_limit > 0);

DO $$
BEGIN
    IF to_regclass('sale_phase') IS NOT NULL THEN   -- monolith: chép giới hạn cho các dòng đã có
        UPDATE user_purchase up SET per_user_limit = s.per_user_limit FROM sale_phase s WHERE s.id = up.sale_phase_id;
    END IF;
END $$;

ALTER TABLE user_purchase ALTER COLUMN per_user_limit SET NOT NULL;
ALTER TABLE user_purchase DROP CONSTRAINT IF EXISTS user_purchase_sale_phase_id_fkey;
