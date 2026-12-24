-- Test mù vòng 2, lô 3.
-- HT5-22: đồ bỏ quên tìm thấy ở chỗ khác trong cửa hàng (ngăn tủ, ghế chờ…), không lấy ra từ máy: machine_id trống, chỗ tìm
-- thấy ghi bằng chữ.
alter table found_items add column if not exists found_place varchar(120);
-- HT5-14: nhân viên đối chiếu người nhận bằng gì. Trống = món trả trước khi có luật này, đồ chưa rõ chủ, hoặc khách tự lấy ở tủ.
alter table found_items add column if not exists return_check varchar(20);
alter table found_items drop constraint if exists found_items_return_check_check;
alter table found_items add constraint found_items_return_check_check
    check (return_check is null or return_check in ('PHONE', 'ORDER_CODE', 'LOCKER_EMPTY'));

-- HT4-10, HT4-14: hai loại tin mới. LAUNDRY_IN_LOCKER_STORE: nhân viên biết khách đã bỏ đồ giặt hộ vào tủ; LAUNDRY_PICKED_UP:
-- chủ đơn biết đồ vừa được lấy khỏi tủ. Chỉ nới ràng buộc.
alter table notifications drop constraint if exists notifications_type_check;
alter table notifications add constraint notifications_type_check
    check (type in ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED', 'UNLOAD_ENDING',
                    'VOUCHER_ISSUED', 'PAYMENT_NOT_RECORDED',
                    'MACHINE_FAULT', 'BOARD_OFFLINE', 'CUSTOMER_ISSUE_NEW', 'PAYMENT_REJECTED_STORE',
                    'WITHDRAWAL_REQUESTED', 'MAINTENANCE_DUE', 'MACHINE_LOCKED_BY_STAFF', 'LOCKER_OVERDUE_STORE',
                    'TICKET_FORWARDED', 'LAUNDRY_ORDER_NEW', 'COMPENSATION_CREDITED', 'LOCKER_DOOR_OPEN',
                    'KIOSK_CODE_LOCKED', 'DRUM_ITEMS_REPORTED', 'LAUNDRY_IN_LOCKER_STORE', 'LAUNDRY_PICKED_UP'));
