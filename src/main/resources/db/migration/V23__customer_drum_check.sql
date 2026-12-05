-- Khách tự kiểm tra lồng tại kiosk: khách sắp dùng chính máy đó mở cửa xem lồng. Lồng trống thì khách xác nhận thay nhân
-- viên (ghi lại đơn của khách để truy được); lồng còn đồ thì báo nhân viên, máy chuyển sang "có đồ bỏ quên": từ đó chỉ
-- nhân viên xác nhận được (phải có người cất giữ đồ).
alter table machines
    add column drum_items_reported boolean not null default false,
    add column drum_items_reported_at timestamptz,
    add column drum_items_note varchar(300),
    add column drum_checked_order_id uuid references orders (id);
