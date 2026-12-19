-- Hạ-1 (H3b): sai mật khẩu 5 lần trong 15 phút thì tài khoản tạm khóa đăng nhập 15 phút; mỗi lần bị chặn trong lúc khóa
-- được ghi vào lịch sử đăng nhập với lý do TOO_MANY_ATTEMPTS.
ALTER TABLE login_events DROP CONSTRAINT IF EXISTS login_events_failure_reason_check;
ALTER TABLE login_events ADD CONSTRAINT login_events_failure_reason_check
    CHECK (failure_reason IN ('UNKNOWN_EMAIL', 'WRONG_PASSWORD', 'ACCOUNT_LOCKED', 'EMAIL_NOT_VERIFIED', 'TOO_MANY_ATTEMPTS'));
