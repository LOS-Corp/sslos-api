-- Đồ bỏ quên cất vào ngăn tủ để khách tự tới lấy ở kiosk (quyết định 13/12/2026). Một lần giữ ngăn vẫn là một dòng
-- locker_assignments, thêm mục đích FOUND_ITEM. Trước đây bảng này chỉ dùng cho đơn giặt hộ.

-- Đơn có đồ bỏ quên là đơn giặt / sấy thường, không có dòng laundry_jobs.
ALTER TABLE locker_assignments DROP CONSTRAINT locker_assignments_order_id_fkey;
ALTER TABLE locker_assignments ADD CONSTRAINT locker_assignments_order_id_fkey
    FOREIGN KEY (order_id) REFERENCES orders (id);

ALTER TABLE locker_assignments DROP CONSTRAINT locker_assignments_purpose_check;
ALTER TABLE locker_assignments ADD CONSTRAINT locker_assignments_purpose_check
    CHECK (purpose IN ('DROP_OFF', 'PICK_UP', 'FOUND_ITEM'));

-- Mỗi đơn giữ nhiều nhất một ngăn cho đồ bỏ quên: khách ra kiosk mở đúng một ngăn.
CREATE UNIQUE INDEX ux_locker_assignments_found_item ON locker_assignments (order_id)
    WHERE purpose = 'FOUND_ITEM' AND active;

ALTER TABLE found_items
    ADD COLUMN locker_assignment_id UUID REFERENCES locker_assignments (id), -- ngăn đang / từng giữ món này
    ADD COLUMN locker_stored_at     TIMESTAMPTZ,                             -- nhân viên bấm "Đã bỏ đồ"; NULL = đang cất
    ADD COLUMN customer_opened_at   TIMESTAMPTZ,                             -- khách mở ngăn ở kiosk, chưa xác nhận đã lấy
    ADD COLUMN called_at            TIMESTAMPTZ,                             -- nhân viên đã gọi khách vãng lai
    ADD COLUMN called_by            UUID REFERENCES users (id);
