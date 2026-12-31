-- Đăng nhập hai lớp (ADR-0032). Khoá nằm trong ứng dụng xác thực của người dùng và ở đây, mã hoá bằng TWO_FACTOR_KEY.
CREATE TABLE two_factor (
    user_id         BIGINT      PRIMARY KEY REFERENCES user_account (id) ON DELETE CASCADE,
    secret          BYTEA,                          -- NULL = đang cài dở, chưa bật
    last_step       BIGINT      NOT NULL DEFAULT 0, -- mỗi mã dùng một lần: chỉ nhận bước 30 giây lớn hơn bước này
    pending_secret  BYTEA,                          -- khoá mới, chờ gõ lại một mã đúng
    pending_until   TIMESTAMPTZ,
    attempts        INT         NOT NULL DEFAULT 0,
    attempts_since  TIMESTAMPTZ NOT NULL
);
CREATE TABLE recovery_code (
    user_id  BIGINT NOT NULL REFERENCES two_factor (user_id) ON DELETE CASCADE,
    hash     BYTEA  NOT NULL,
    PRIMARY KEY (user_id, hash)
);
