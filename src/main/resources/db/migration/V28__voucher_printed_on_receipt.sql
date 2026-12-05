-- Mã giảm giá in sẵn trên hoá đơn (quyết định 04/12/2026): đơn tự giặt / sấy trả xong (đặt ngay ở kiosk) hoặc check-in ở
-- kiosk (đặt trước trên app) thì kiosk in hoá đơn kèm QR vé và một mã giảm giá ở trạng thái PENDING (chờ check-out).
-- Khách lấy hết đồ, quét lại QR ở kiosk và xác nhận lồng sạch thì mã mới có hiệu lực (ISSUED); hạn dùng tính từ lúc đó.
-- Đơn kết thúc mà khách không check-out ở kiosk: mã PENDING bị thu hồi (REVOKED, activated_at null).

alter table vouchers drop constraint if exists vouchers_status_check;
alter table vouchers add constraint vouchers_status_check check (status in ('PENDING', 'ISSUED', 'USED', 'REVOKED'));

alter table vouchers alter column expires_at drop not null;
alter table vouchers add column activated_at timestamptz;
update vouchers set activated_at = issued_at;
alter table vouchers add constraint vouchers_active_dates_check
    check (status = 'PENDING' or (status = 'REVOKED' and activated_at is null)
           or (activated_at is not null and expires_at is not null));

create index ix_vouchers_pending on vouchers (source_order_id) where status = 'PENDING';
