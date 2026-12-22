-- Mỗi thời điểm một suất diễn có tối đa một đợt bán đang mở, thuộc bất kỳ loại nào (trước đây chỉ ràng buộc GENERAL).
ALTER TABLE sale_phase DROP CONSTRAINT sale_phase_general_no_overlap;
ALTER TABLE sale_phase ADD CONSTRAINT sale_phase_no_overlap
    EXCLUDE USING gist (performance_id WITH =, tstzrange(starts_at, ends_at) WITH &&);

ALTER TABLE sale_phase
    ADD COLUMN registration_ends_at TIMESTAMPTZ,  -- VERIFIED_FAN: hạn đăng ký, bốc thăm ngay sau đó
    ADD COLUMN winner_count INT CHECK (winner_count > 0),
    ADD COLUMN lottery_seed BYTEA,                -- giữ kín tới khi bốc thăm; sha256 của nó được công bố từ đầu
    ADD COLUMN drawn_at TIMESTAMPTZ,
    ADD CONSTRAINT sale_phase_presale_has_code CHECK (kind <> 'PRESALE' OR access_code_hash IS NOT NULL),
    ADD CONSTRAINT sale_phase_lottery_complete CHECK (kind <> 'VERIFIED_FAN'
        OR (registration_ends_at < starts_at AND winner_count IS NOT NULL AND lottery_seed IS NOT NULL));

-- Ai được mua trong đợt PRESALE (nhập đúng mã) và VERIFIED_FAN (trúng thăm)
CREATE TABLE sale_phase_access (
    sale_phase_id  BIGINT      NOT NULL REFERENCES sale_phase (id),
    user_id        BIGINT      NOT NULL,
    granted_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (sale_phase_id, user_id)
);

CREATE TABLE sale_phase_registration (
    sale_phase_id  BIGINT      NOT NULL REFERENCES sale_phase (id),
    user_id        BIGINT      NOT NULL,
    device_id      TEXT        NOT NULL,
    registered_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (sale_phase_id, user_id)
);
