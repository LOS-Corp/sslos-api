-- Bỏ SMS (quyết định 04/12/2026). Khách có tài khoản nhận thông báo trong app và qua email (SMTP, email tài khoản).
-- Khách vãng lai không nhận thông báo: tra cứu đơn bằng QR hoặc mã đơn + số điện thoại.

delete from notifications where channel = 'SMS' or user_id is null;
alter table notifications drop column phone;   -- kéo theo ràng buộc "user_id hoặc phone phải có"
alter table notifications alter column user_id set not null;

alter table notifications drop constraint if exists notifications_channel_check;
alter table notifications add constraint notifications_channel_check check (channel in ('IN_APP', 'PUSH', 'EMAIL'));
