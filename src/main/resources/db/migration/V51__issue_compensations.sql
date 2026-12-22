-- Hoàn tiền / bồi thường do chủ cửa hàng duyệt trên phiếu báo lỗi (quyết định A2, 22/12/2026). Hoàn tiền tự động đã bỏ ở V34;
-- từ nay chủ cửa hàng ghi MỘT khoản cho mỗi phiếu gửi cửa hàng: cộng ví (phiếu có tài khoản người gửi) hoặc chuyển khoản tay
-- (mã giao dịch bắt buộc, chứng từ tùy chọn). Khoản này trừ khỏi doanh thu ở báo cáo (thực thu = gộp − hoàn / bồi thường).

-- 1. Bảng khiếu nại giặt hộ từ V1: không mã nào dùng, không có dòng. Gỡ liên kết sổ cái ví trước khi xóa.
alter table wallet_transactions drop constraint if exists wallet_transactions_claim_id_fkey;
drop table laundry_claims cascade;   -- cascade: phòng khi khóa ngoại sổ cái mang tên khác

-- 2. Khoản hoàn / bồi thường: mỗi phiếu đúng một khoản.
create table issue_compensations (
    id                  uuid primary key,
    issue_id            uuid         not null unique references issue_reports (id),
    amount              bigint       not null check (amount > 0),
    method              varchar(20)  not null check (method in ('WALLET', 'BANK_TRANSFER')),
    note                varchar(255) not null,
    transfer_reference  varchar(100),
    proof_attachment_id uuid references attachments (id),
    decided_by          uuid         not null references users (id),
    decided_at          timestamptz  not null,
    -- Chuyển khoản tay phải có mã giao dịch; cộng ví thì không có mã, không có chứng từ.
    check (method <> 'BANK_TRANSFER' or (transfer_reference is not null and length(btrim(transfer_reference)) > 0)),
    check (method <> 'WALLET' or (transfer_reference is null and proof_attachment_id is null))
);
-- Báo cáo doanh thu cộng theo ngày quyết định.
create index ix_issue_compensations_decided_at on issue_compensations (decided_at);

-- 3. Dòng sổ cái COMPENSATION trỏ tới khoản bồi thường mới (giữ UNIQUE và CHECK loại giao dịch của V34).
alter table wallet_transactions add constraint wallet_transactions_claim_id_fkey
    foreign key (claim_id) references issue_compensations (id);

-- 4. Chứng từ chuyển khoản gắn với phiếu báo lỗi; LAUNDRY_CLAIM không còn đối tượng.
delete from attachments where owner_type = 'LAUNDRY_CLAIM';
alter table attachments drop constraint attachments_owner_type_check;
alter table attachments add constraint attachments_owner_type_check
    check (owner_type in ('LAUNDRY_JOB', 'FOUND_ITEM', 'WITHDRAWAL', 'ISSUE_COMPENSATION'));

-- 5. Thông báo cho khách khi cửa hàng cộng tiền vào ví.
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
                    'TICKET_FORWARDED', 'LAUNDRY_ORDER_NEW', 'COMPENSATION_CREDITED'));
