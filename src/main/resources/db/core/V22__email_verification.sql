-- Xác minh email (ADR-0015 mục 6)
ALTER TABLE user_account ADD COLUMN email_verified_at TIMESTAMPTZ;
-- Tài khoản có từ trước khi có luật này thì không bắt làm lại: họ có thể đang giữ vé.
UPDATE user_account SET email_verified_at = created_at;

-- Mỗi tài khoản một mã đang chờ; xin mã mới thì mã cũ hết dùng được.
CREATE TABLE email_verification (
    user_id     BIGINT      PRIMARY KEY REFERENCES user_account (id) ON DELETE CASCADE,
    code        TEXT        NOT NULL,
    attempts    INT         NOT NULL DEFAULT 0,
    sent_at     TIMESTAMPTZ NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL
);
