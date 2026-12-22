-- Id bắt đầu từ 1 tỉ để không trùng các id tự chọn trong dev/load test (header X-User-Id)
CREATE TABLE user_account (
    id             BIGINT GENERATED ALWAYS AS IDENTITY (START WITH 1000000000) PRIMARY KEY,
    email          TEXT        NOT NULL UNIQUE CHECK (email = lower(email)),
    password_hash  TEXT        NOT NULL,
    role           TEXT        NOT NULL DEFAULT 'USER' CHECK (role IN ('USER', 'ADMIN')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
