-- Test mù vòng 2, lô 5.
-- HT8-12: người khác (quản trị viên, chủ cửa hàng) vừa đặt mật khẩu cho tài khoản cửa hàng thì chủ tài khoản phải đổi mật
-- khẩu trước khi làm việc khác. Tài khoản đang có: không bị bắt đổi.
alter table users add column if not exists must_change_password boolean not null default false;
-- HT8-01: email không có tài khoản cũng bị tạm khóa sau 5 lần sai, đếm theo email đã gõ.
create index if not exists ix_login_events_unknown_email on login_events (email, occurred_at desc)
    where failure_reason = 'UNKNOWN_EMAIL';
