-- Mỗi thời điểm một suất diễn có tối đa một đợt GENERAL đang mở, để "đợt nào đang bán" luôn có đúng một đáp án.
-- btree_gist: cho phép dùng `=` trên bigint trong exclusion constraint.
CREATE EXTENSION IF NOT EXISTS btree_gist;

ALTER TABLE sale_phase ADD CONSTRAINT sale_phase_general_no_overlap
    EXCLUDE USING gist (performance_id WITH =, tstzrange(starts_at, ends_at) WITH &&) WHERE (kind = 'GENERAL');
