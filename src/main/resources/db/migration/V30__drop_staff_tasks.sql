-- Bỏ tính năng phân công nhiệm vụ (quyết định 04/12/2026): Chủ cửa hàng không giao việc cho nhân viên trên hệ thống nữa,
-- màn "Phân công nhiệm vụ" / "Việc của tôi" và API /api/owner/tasks, /api/staff/tasks đã gỡ. Xoá luôn bảng (và chỉ mục).
-- Nhật ký thao tác cũ (TASK_ASSIGNED, TASK_UPDATED, TASK_STATUS_CHANGED) vẫn giữ trong audit_logs.
drop table if exists staff_tasks;
