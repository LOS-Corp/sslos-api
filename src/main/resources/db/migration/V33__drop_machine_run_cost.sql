-- Bỏ chi phí trung bình mỗi lượt máy (quyết định 04/12/2026): báo cáo chỉ tính doanh thu theo tiền khách trả, không còn
-- "lợi nhuận ước tính". Hai cột thêm ở V7 không còn dùng.
alter table store_settings drop column wash_cost_per_run_vnd;
alter table store_settings drop column dry_cost_per_run_vnd;
