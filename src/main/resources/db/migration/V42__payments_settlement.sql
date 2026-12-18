-- Tiền về nhưng không ghi nhận (REJECTED, UAT CUW-23 / OWN-20): hệ thống vẫn không tự hoàn (V34). Khách được báo và gửi báo
-- lỗi loại Hoàn tiền; chủ cửa hàng tự chuyển trả rồi đánh dấu "đã trả lại" ở đây (ai, lúc nào, ghi chú). Chưa đánh dấu là
-- việc cần làm ở Tổng quan.
ALTER TABLE payments ADD COLUMN settled_at TIMESTAMPTZ;
ALTER TABLE payments ADD COLUMN settled_by UUID REFERENCES users (id);
ALTER TABLE payments ADD COLUMN settled_note TEXT;
ALTER TABLE payments ADD CONSTRAINT payments_settled_only_rejected
    CHECK (settled_at IS NULL OR status = 'REJECTED');
CREATE INDEX ix_payments_rejected_unsettled ON payments (created_at)
    WHERE status = 'REJECTED' AND settled_at IS NULL;

-- Thông báo cho khách: khoản tiền về không được ghi nhận cho đơn.
alter table notifications drop constraint if exists notifications_type_check;
alter table notifications add constraint notifications_type_check
    check (type in ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED', 'UNLOAD_ENDING',
                    'VOUCHER_ISSUED', 'PAYMENT_NOT_RECORDED'));
