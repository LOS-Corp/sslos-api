-- P3: mã mở tủ 6 số dùng song song QR cho vé gửi / nhận đồ giặt hộ. Chỉ lưu HMAC của mã (otp_hash); mã rõ được tính lại
-- từ bí mật QR và id vé để hiện cho chủ đơn. Vé đồ bỏ quên không có mã (otp_hash để trống).
alter table locker_assignments add column otp_hash varchar(64) null;

-- Hai vé đang hiệu lực không được trùng mã: kiosk tra mã nhập tay ra đúng một vé.
create unique index ux_locker_assignments_active_otp on locker_assignments (otp_hash)
    where active and otp_hash is not null;
