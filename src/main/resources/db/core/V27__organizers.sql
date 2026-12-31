-- Mỗi ban tổ chức chỉ quản lý sự kiện của mình (ADR-0031)
CREATE TABLE organizer (
    id          BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name        TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX organizer_name_idx ON organizer (lower(name));

-- NULL = chưa giao cho ai, chỉ admin quản lý. event.organizer vẫn là tên người mua đọc.
ALTER TABLE event ADD COLUMN organizer_id BIGINT REFERENCES organizer (id);
CREATE INDEX event_organizer_idx ON event (organizer_id, id) WHERE organizer_id IS NOT NULL;

-- GATE: NULL = quét được mọi sự kiện, như trước đây
ALTER TABLE user_account ADD COLUMN organizer_id BIGINT REFERENCES organizer (id);
CREATE INDEX user_account_organizer_idx ON user_account (organizer_id) WHERE organizer_id IS NOT NULL;
ALTER TABLE user_account DROP CONSTRAINT user_account_role_check;
ALTER TABLE user_account ADD CONSTRAINT user_account_role_check CHECK (CASE role
    WHEN 'ORGANIZER' THEN organizer_id IS NOT NULL
    WHEN 'GATE' THEN true
    WHEN 'USER' THEN organizer_id IS NULL
    WHEN 'ADMIN' THEN organizer_id IS NULL
    ELSE false END);
