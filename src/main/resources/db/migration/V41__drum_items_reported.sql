-- Khách sau mở cửa thấy lồng còn đồ của khách trước và báo ở kiosk: máy khóa tới khi nhân viên cất đồ (ghi nhận đồ bỏ
-- quên) hoặc xác nhận lồng trống. Khác V24: máy chỉ chờ xem lồng mà chưa ai báo còn đồ thì vẫn bán.
ALTER TABLE machines ADD COLUMN drum_items_reported_at TIMESTAMPTZ;
