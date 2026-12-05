-- Đồ bỏ quên (quyết định 03/12/2026): cửa hàng không tính phí giữ đồ (nhân viên chỉ thu giữ để máy nhường khách sau),
-- giữ 5 ngày rồi thanh lý. Nhân viên chọn nhanh loại đồ khi ghi nhận; có vật dụng cá nhân thì đánh dấu để cất riêng.

alter table store_settings alter column lost_item_dispose_days set default 5;
alter table store_settings alter column lost_item_fee_per_day set default 0;
-- 14 (V25) và 30 (V1) là mặc định cũ; cửa hàng tự chỉnh số khác thì giữ nguyên.
update store_settings set lost_item_dispose_days = 5 where lost_item_dispose_days in (14, 30);
update store_settings set lost_item_fee_per_day = 0;

alter table found_items add column valuables boolean not null default false;

-- Đồ đang giữ: không còn phí, giữ miễn phí tới hạn thanh lý.
update found_items set free_until = dispose_after, storage_fee_amount = 0 where status = 'STORED';
