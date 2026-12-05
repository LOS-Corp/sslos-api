-- Đồ bỏ quên trong lồng giặt / sấy làm như tiệm tự phục vụ có nhân viên trực: máy không bao giờ khóa vì lồng còn đồ.
-- Khách sau thấy lồng còn đồ thì gọi nhân viên; chỉ nhân viên được đụng vào đồ: lấy ra, bỏ túi dán mã đơn, cất kệ và ghi
-- nhận vào found_items (§10.2, bảng có từ V1). Bỏ luồng V21–V24 (khóa máy chờ nhân viên kiểm tra lồng, khách báo "lồng còn
-- đồ", khách chờ máy có đồ bỏ quên).

update machines set drum_check_required = false, drum_items_reported = false
where drum_check_required or drum_items_reported;

alter table machines
    drop column drum_check_required,
    drop column drum_check_since,
    drop column drum_checked_at,
    drop column drum_checked_by,
    drop column drum_check_note,
    drop column drum_items_reported,
    drop column drum_items_reported_at,
    drop column drum_items_note;

drop index if exists order_legs_drum_wait_idx;
alter table order_legs drop column drum_wait_since;

-- "Máy đã sẵn sàng" chỉ dùng khi máy được mở lại sau khi kiểm tra lồng (V22).
delete from notifications where type = 'MACHINE_READY';
alter table notifications drop constraint if exists notifications_type_check;
alter table notifications add constraint notifications_type_check
    check (type in ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'REFUND_ISSUED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED', 'UNLOAD_ENDING'));

-- Giữ đồ bỏ quên 14 ngày rồi thanh lý (quyết định 03/12/2026); cửa hàng nào đã tự chỉnh thì giữ nguyên.
alter table store_settings alter column lost_item_dispose_days set default 14;
update store_settings set lost_item_dispose_days = 14 where lost_item_dispose_days = 30;

-- Danh sách nhân viên: đồ đang giữ theo thời điểm nhặt được; đồ của một máy.
create index if not exists ix_found_items_status_found on found_items (status, found_at desc);
create index if not exists ix_found_items_machine on found_items (machine_id);
