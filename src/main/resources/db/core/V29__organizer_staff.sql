-- Ban tổ chức tự thêm người và máy quét (ADR-0033)
-- Máy quét là một tài khoản GATE không có hộp thư: có tên ở đây thì cột email chỉ là tên đăng nhập.
ALTER TABLE user_account ADD COLUMN scanner_name TEXT;

-- Người được mời phải tự nhận. Mời một email chưa có tài khoản cũng được: họ đăng ký xong thì thấy.
CREATE TABLE staff_invite (
    id            BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    organizer_id  BIGINT      NOT NULL REFERENCES organizer (id),
    email         TEXT        NOT NULL CHECK (email = lower(email)),
    role          TEXT        NOT NULL CHECK (role IN ('ORGANIZER', 'GATE')),
    invited_by    BIGINT      NOT NULL,  -- người này hết quyền thì lời mời cũng hết hiệu lực
    created_at    TIMESTAMPTZ NOT NULL,
    expires_at    TIMESTAMPTZ NOT NULL,
    UNIQUE (organizer_id, email)
);
CREATE INDEX staff_invite_email_idx ON staff_invite (email);
