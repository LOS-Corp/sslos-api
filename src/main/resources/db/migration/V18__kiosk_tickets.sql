-- Khách gửi ticket ngay tại kiosk (không cần tài khoản): ticket gắn với kiosk thay cho người dùng, kèm số điện thoại
-- liên hệ (không bắt buộc) để cửa hàng / quản trị gọi lại.
ALTER TABLE issue_reports ALTER COLUMN reporter_id DROP NOT NULL;
ALTER TABLE issue_reports
    ADD COLUMN kiosk_id      UUID REFERENCES kiosks (id),
    ADD COLUMN contact_phone VARCHAR(20),
    ADD CONSTRAINT issue_reports_reporter_check CHECK (reporter_id IS NOT NULL OR kiosk_id IS NOT NULL);
