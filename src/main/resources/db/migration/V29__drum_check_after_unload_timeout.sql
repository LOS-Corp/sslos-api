-- Kiểm tra lồng (quyết định 04/12/2026): hết giờ lấy đồ mà khách không check-out ở kiosk (không ai xác nhận lồng trống)
-- thì máy giữ thêm phần "dọn máy" (cleanup_minutes) và nhân viên được nhắc ra xem lồng trước khi khách sau bỏ đồ.
-- Nhân viên bấm "Lồng trống" (hoặc ghi đồ bỏ quên) thì máy nhả ngay. Khách check-out / bấm "Đã lấy hết đồ": nhả ngay,
-- không cần kiểm tra.
alter table order_legs add column drum_check_due_at timestamptz;
alter table order_legs add column drum_checked_at timestamptz;
create index ix_order_legs_drum_check on order_legs (machine_id)
    where drum_check_due_at is not null and drum_checked_at is null;
