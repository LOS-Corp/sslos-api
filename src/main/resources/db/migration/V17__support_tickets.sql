-- Báo lỗi của khách mở rộng thành ticket hỗ trợ:
--   * Người gửi: khách hàng (như cũ), nhân viên hoặc chủ cửa hàng (gửi lên Quản trị viên).
--   * Nơi nhận theo danh mục: STORE (cửa hàng xử lý) hoặc ADMIN (quản trị hệ thống xử lý). Ticket của nhân viên / chủ
--     cửa hàng luôn tới ADMIN. Quản trị viên xem và xử lý được mọi ticket.
--   * Danh mục mới cho việc của quản trị hệ thống: APP (lỗi ứng dụng / web), ACCOUNT (tài khoản, đăng nhập),
--     DEVICE (bo điều khiển, kiosk, kết nối).
ALTER TABLE issue_reports DROP CONSTRAINT IF EXISTS issue_reports_category_check;
ALTER TABLE issue_reports ADD CONSTRAINT issue_reports_category_check
    CHECK (category IN ('MACHINE_ERROR', 'PAYMENT', 'LOCKER', 'LAUNDRY', 'SERVICE', 'OTHER', 'APP', 'ACCOUNT', 'DEVICE'));

ALTER TABLE issue_reports
    ADD COLUMN reporter_role VARCHAR(8) NOT NULL DEFAULT 'CUSTOMER'
        CHECK (reporter_role IN ('CUSTOMER', 'STAFF', 'OWNER')),
    ADD COLUMN target VARCHAR(5) NOT NULL DEFAULT 'STORE'
        CHECK (target IN ('STORE', 'ADMIN'));

CREATE INDEX ix_issue_reports_target_open ON issue_reports (target, created_at) WHERE status IN ('OPEN', 'IN_PROGRESS');
