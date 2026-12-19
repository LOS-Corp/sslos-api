-- Hạ-1 (H3b): lần đặt lại / đổi mật khẩu gần nhất. Khóa đăng nhập (5 lần sai / 15 phút) chỉ đếm lần sai sau mốc này,
-- nên đặt lại mật khẩu qua email mở khóa ngay (mở được liên kết trong hộp thư = chủ tài khoản).
ALTER TABLE users ADD COLUMN IF NOT EXISTS password_changed_at TIMESTAMPTZ;
