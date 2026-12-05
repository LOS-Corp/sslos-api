-- Định tuyến ticket của khách: chỉ việc của chủ cửa hàng (yêu cầu hoàn tiền, đồ giặt hộ, dịch vụ / nhân viên) tới cửa
-- hàng; mọi vấn đề kỹ thuật (máy, thanh toán, tủ, ứng dụng, tài khoản, thiết bị, khác) tới Quản trị viên.
ALTER TABLE issue_reports DROP CONSTRAINT IF EXISTS issue_reports_category_check;
ALTER TABLE issue_reports ADD CONSTRAINT issue_reports_category_check
    CHECK (category IN ('MACHINE_ERROR', 'PAYMENT', 'LOCKER', 'LAUNDRY', 'SERVICE', 'OTHER', 'APP', 'ACCOUNT', 'DEVICE',
                        'REFUND'));

-- Ticket của khách đang mở: chuyển theo luật mới (ticket đã đóng giữ nguyên lịch sử).
UPDATE issue_reports
SET target = CASE WHEN category IN ('REFUND', 'LAUNDRY', 'SERVICE') THEN 'STORE' ELSE 'ADMIN' END
WHERE reporter_role = 'CUSTOMER' AND status IN ('OPEN', 'IN_PROGRESS');
