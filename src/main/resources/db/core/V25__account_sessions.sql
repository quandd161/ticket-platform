-- Thu hồi token, đặt lại mật khẩu, khoá tài khoản (ADR-0015 mục 7, 8)
-- Token mang số thế hệ lúc cấp; đổi mật khẩu, đổi quyền hay khoá thì tăng số này và mọi token cũ chết.
ALTER TABLE user_account ADD COLUMN session_generation INT NOT NULL DEFAULT 0;
ALTER TABLE user_account ADD COLUMN sessions_ended_at TIMESTAMPTZ;
ALTER TABLE user_account ADD COLUMN locked_at TIMESTAMPTZ;
CREATE INDEX user_account_sessions_ended_idx ON user_account (sessions_ended_at) WHERE sessions_ended_at IS NOT NULL;

CREATE TABLE password_reset (
    user_id     BIGINT      PRIMARY KEY REFERENCES user_account (id) ON DELETE CASCADE,
    code        TEXT        NOT NULL,
    sent_at     TIMESTAMPTZ NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL
);
