-- Khách đã tới (quét vé) hoặc máy giặt đã xong (máy sấy của đơn giặt + sấy) mà máy được gán còn chờ nhân viên kiểm tra
-- lồng: lỗi phía cửa hàng. Từ lúc này hạn check-in / hạn chuyển đồ không tính, đơn không bị coi là không đến; nhân viên
-- xác nhận lồng trống thì hạn tính lại từ đầu; chờ quá lâu thì chuyển máy hoặc hoàn 100% như máy hỏng (§12).
alter table order_legs add column drum_wait_since timestamptz;
create index order_legs_drum_wait_idx on order_legs (drum_wait_since) where drum_wait_since is not null;

-- Báo khách: máy đã được kiểm tra xong, mời quay lại dùng.
alter table notifications drop constraint if exists notifications_type_check;
alter table notifications add constraint notifications_type_check
    check (type in ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'REFUND_ISSUED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED', 'MACHINE_READY'));
