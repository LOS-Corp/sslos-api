-- Giặt hộ chia nhiều mẻ: đồ nhiều hơn sức chứa một máy thì nhân viên chạy nhiều máy cùng lúc (hoặc nối tiếp) cho cùng
-- một đơn. Bỏ giới hạn "một đơn một lượt đang mở"; mỗi máy vẫn chỉ chạy một lượt giặt hộ một lúc (kiểm ở service).
DROP INDEX IF EXISTS ux_laundry_machine_runs_open;
CREATE INDEX ix_laundry_machine_runs_order_open ON laundry_machine_runs (order_id)
    WHERE status IN ('AUTHORIZED', 'RUNNING');
