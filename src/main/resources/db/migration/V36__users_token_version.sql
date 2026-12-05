-- Phiên bản token: access token (JWT) mang claim ver; tăng số này thì mọi access token cấp trước đó bị từ chối ngay
-- (đổi / đặt lại mật khẩu, đăng xuất, khóa tài khoản, đổi vai trò), không phải chờ hết hạn 15 phút.
alter table users add column token_version integer not null default 0;
