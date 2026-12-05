-- Xác thực email khi khách tự đăng ký: chưa bấm liên kết trong email thì chưa đăng nhập được.
-- Tài khoản có sẵn (và tài khoản do chủ cửa hàng / quản trị viên tạo) coi như đã xác thực.
UPDATE users SET email_verified_at = COALESCE(email_verified_at, created_at, now()) WHERE email_verified_at IS NULL;

CREATE TABLE email_verification_tokens (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id    UUID        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at    TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_email_verification_tokens_user ON email_verification_tokens (user_id, created_at DESC);

-- Lịch sử đăng nhập ghi thêm lần đăng nhập đúng mật khẩu nhưng email chưa xác thực.
ALTER TABLE login_events DROP CONSTRAINT IF EXISTS login_events_failure_reason_check;
ALTER TABLE login_events ADD CONSTRAINT login_events_failure_reason_check
    CHECK (failure_reason IN ('UNKNOWN_EMAIL', 'WRONG_PASSWORD', 'ACCOUNT_LOCKED', 'EMAIL_NOT_VERIFIED'));
