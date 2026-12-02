-- Lồng giặt theo cách tiệm tự phục vụ: máy chạy xong là dùng được ngay (khách lượt trước tự lấy đồ, khách sau tự nhìn
-- lồng trước khi bỏ đồ). drum_check_required chỉ còn bật khi có người báo lồng còn đồ (máy khóa chờ nhân viên cất đồ);
-- bỏ việc khách tự xác nhận lồng trống tại kiosk (V23).
update machines
set drum_check_required = false,
    drum_check_since    = null
where drum_check_required
  and not drum_items_reported;

alter table machines drop column drum_checked_order_id;

-- Nhắc "sắp hết giờ lấy đồ" (khách thường ra ngoài trong lúc máy chạy).
alter table notifications drop constraint if exists notifications_type_check;
alter table notifications add constraint notifications_type_check
    check (type in ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'REFUND_ISSUED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED', 'MACHINE_READY',
                    'UNLOAD_ENDING'));
