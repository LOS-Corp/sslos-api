-- Lồng giặt / sấy: máy chạy xong không có nghĩa là dùng được ngay. Từ lúc máy bắt đầu chạy một lượt, lồng có thể còn đồ;
-- nhân viên phải xác nhận lồng trống thì máy mới nhận khách tiếp theo (check-in, bán lượt ngay tại kiosk).
alter table machines
    add column drum_check_required boolean not null default false,
    add column drum_check_since timestamptz,
    add column drum_checked_at timestamptz,
    add column drum_checked_by uuid references users (id),
    add column drum_check_note varchar(300);
