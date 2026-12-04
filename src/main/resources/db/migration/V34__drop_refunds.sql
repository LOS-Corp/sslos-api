-- Bỏ hoàn tiền (quyết định 04/12/2026): hệ thống không hoàn tiền dưới bất kỳ hình thức nào. Khách cần lấy lại tiền thì gửi
-- báo lỗi loại REFUND kèm mã đơn; chủ cửa hàng tự chuyển khoản bằng app ngân hàng rồi đóng báo lỗi. Hủy không còn "miễn phí /
-- muộn" theo mốc thời gian: khách hủy là CUSTOMER (không tính vi phạm), chỉ NO_SHOW tính vi phạm. Ví vẫn giữ.

-- 1. Khoản hoàn và hạn kiểm "hoàn không vượt số đã trả".
drop table refunds cascade;
drop function if exists check_refund_cap();

-- 2. Ví: bỏ liên kết khoản hoàn. Giao dịch REFUND cũ vẫn giữ để số dư khớp sổ, không phát sinh mới.
alter table wallet_transactions drop column refund_id;   -- kéo theo ràng buộc kiểm loại giao dịch (có nhắc refund_id)
alter table wallet_transactions add constraint wallet_transactions_check check (
    (entry_type = 'REFUND'             AND amount > 0 AND held_delta = 0) OR
    (entry_type = 'COMPENSATION'       AND amount > 0 AND held_delta = 0 AND claim_id IS NOT NULL) OR
    (entry_type = 'PAYMENT'            AND amount < 0 AND held_delta = 0 AND payment_id IS NOT NULL) OR
    (entry_type = 'WITHDRAWAL_HOLD'    AND amount < 0 AND held_delta = -amount AND withdrawal_id IS NOT NULL) OR
    (entry_type = 'WITHDRAWAL_RELEASE' AND amount > 0 AND held_delta = -amount AND withdrawal_id IS NOT NULL) OR
    (entry_type = 'WITHDRAWAL_PAYOUT'  AND amount = 0 AND held_delta < 0 AND withdrawal_id IS NOT NULL)
);

-- 3. Đơn: không còn số đã hoàn / số giữ lại; loại hủy FREE, LATE gộp thành CUSTOMER.
alter table orders drop column refunded_amount;    -- kéo theo ràng buộc refunded + forfeited <= paid
alter table orders drop column forfeited_amount;
alter table orders drop column counts_as_violation;  -- kéo theo ix_orders_violations; tạo lại bên dưới
alter table orders drop constraint orders_cancellation_kind_check;
update orders set cancellation_kind = 'CUSTOMER' where cancellation_kind in ('FREE', 'LATE');
alter table orders add constraint orders_cancellation_kind_check
    check (cancellation_kind in ('CUSTOMER', 'NO_SHOW', 'STORE_FAULT', 'UNPAID'));
-- Vi phạm (§11.1): chỉ đơn đặt trước không đến. Khách hủy, lỗi cửa hàng không tính.
alter table orders add column counts_as_violation boolean generated always as
    (channel = 'APP' and cancellation_kind is not null and cancellation_kind = 'NO_SHOW') stored;
create index ix_orders_violations on orders (customer_id, cancelled_at) where counts_as_violation;

-- Bản chụp tham số của đơn: bỏ % giữ lại và hạn hủy miễn phí; hạn hủy miễn phí trước giờ bắt đầu thành hạn đổi giờ.
update orders set policy_snapshot = (policy_snapshot - 'forfeitPercent' - 'freeCancelAfterBookingMinutes' - 'freeCancelBeforeMinutes')
    || jsonb_build_object('rescheduleBeforeMinutes', coalesce((policy_snapshot ->> 'freeCancelBeforeMinutes')::int, 60))
where policy_snapshot ? 'freeCancelBeforeMinutes' or policy_snapshot ? 'forfeitPercent'
   or policy_snapshot ? 'freeCancelAfterBookingMinutes';

-- 4. Cài đặt: bỏ hạn mức hoàn của nhân viên và hạn hủy miễn phí sau khi đặt; hạn hủy miễn phí trước giờ bắt đầu chỉ còn
--    dùng cho đổi giờ.
alter table store_settings drop column staff_refund_limit_vnd;
alter table store_settings drop column free_cancel_after_booking_minutes;
alter table store_settings rename column free_cancel_before_minutes to reschedule_before_minutes;

-- 5. Thông báo "Hoàn tiền" và tệp đính kèm chứng từ hoàn.
delete from notifications where type = 'REFUND_ISSUED';
alter table notifications drop constraint if exists notifications_type_check;
alter table notifications add constraint notifications_type_check
    check (type in ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED', 'UNLOAD_ENDING',
                    'VOUCHER_ISSUED'));

delete from attachments where owner_type = 'REFUND';
alter table attachments drop constraint attachments_owner_type_check;
alter table attachments add constraint attachments_owner_type_check
    check (owner_type in ('LAUNDRY_JOB', 'FOUND_ITEM', 'WITHDRAWAL', 'LAUNDRY_CLAIM'));
