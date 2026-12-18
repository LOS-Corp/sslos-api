-- UAT ADM-14: V20 đã chuyển mọi ticket kỹ thuật đang mở của khách (máy, thanh toán, tủ, thiết bị, khác) sang Quản trị viên.
-- Luật hiện hành (IssueReport.routeFor) gửi những việc đó về cửa hàng, chỉ ứng dụng / tài khoản lên Quản trị viên, nhưng
-- chưa có migration kéo ticket cũ về: chúng kẹt ở Quản trị viên, chủ cửa hàng không thấy, cờ "Khách báo lỗi" không đếm.
-- Chỉ ticket của khách còn mở; ticket đã đóng giữ nguyên lịch sử, ticket của nhân viên / chủ cửa hàng giữ nơi nhận cũ.

-- Ticket đang xử lý mà người nhận việc là Quản trị viên: trả về OPEN, bỏ người nhận để cửa hàng nhận lại từ đầu
-- (cùng quy tắc với nút "Chuyển cửa hàng": nơi nhận mới nhận lại việc). Chạy trước câu đổi target bên dưới.
UPDATE issue_reports r
SET status = 'OPEN', handled_by = NULL
WHERE r.reporter_role = 'CUSTOMER'
  AND r.status = 'IN_PROGRESS'
  AND r.target = 'ADMIN'
  AND r.category NOT IN ('APP', 'ACCOUNT')
  AND EXISTS (SELECT 1 FROM user_roles ur WHERE ur.user_id = r.handled_by AND ur.role = 'ADMIN');

UPDATE issue_reports
SET target = 'STORE'
WHERE reporter_role = 'CUSTOMER'
  AND status IN ('OPEN', 'IN_PROGRESS')
  AND target = 'ADMIN'
  AND category NOT IN ('APP', 'ACCOUNT');
