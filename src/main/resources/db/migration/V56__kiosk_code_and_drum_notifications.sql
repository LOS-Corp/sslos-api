-- Test mù vòng 2, lô 2 (HT2-02, HT5-07): hai loại tin cho nhân viên / chủ cửa hàng. KIOSK_CODE_LOCKED: kiosk khóa nhập mã mở tủ
-- vì sai nhiều lần; DRUM_ITEMS_REPORTED: khách báo lồng máy còn đồ của khách trước. Chỉ nới ràng buộc.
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
                    'KIOSK_CODE_LOCKED', 'DRUM_ITEMS_REPORTED'));
