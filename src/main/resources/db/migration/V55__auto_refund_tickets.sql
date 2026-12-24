-- Tiền và hủy đơn (test mù vòng 2, lô 1). Chỉ thêm cột và nới ràng buộc: bản backend cũ vẫn chạy được trên cấu trúc này.

-- 1. Phiếu Hoàn tiền hệ thống tự tạo khi đơn (hoặc riêng chặng sấy) mất vì lỗi cửa hàng: suggested_amount là số tiền đề nghị
--    hoàn; khác null khi và chỉ khi phiếu do hệ thống tạo. Tài khoản nhận tiền do khách kiosk tự điền, sửa được tới khi chủ
--    cửa hàng ghi khoản hoàn.
alter table issue_reports
    add column suggested_amount      bigint,
    add column payout_bank_bin       varchar(10),
    add column payout_bank_name      varchar(120),
    add column payout_account_number varchar(30),
    add column payout_account_name   varchar(120),
    add column payout_updated_at     timestamptz,
    add constraint issue_reports_suggested_amount_check check (suggested_amount is null or suggested_amount > 0),
    -- Có tài khoản nhận tiền thì phải đủ ngân hàng, số tài khoản, tên chủ tài khoản (tên ngân hàng tùy chọn như lệnh rút ví).
    add constraint issue_reports_payout_check check (
        (payout_account_number is null and payout_bank_bin is null and payout_account_name is null and payout_updated_at is null)
        or (payout_account_number is not null and payout_bank_bin is not null and payout_account_name is not null
            and payout_updated_at is not null));

-- Tìm phiếu của một đơn (chống trùng, tổng đã hoàn ở dữ liệu đơn).
create index ix_issue_reports_order on issue_reports (order_id) where order_id is not null;

-- 2. Hoàn bằng tiền mặt: không có mã giao dịch, không chứng từ, bắt buộc ghi người nhận.
alter table issue_compensations
    add column recipient_name varchar(120),
    drop constraint issue_compensations_method_check,
    add constraint issue_compensations_method_check check (method in ('WALLET', 'BANK_TRANSFER', 'CASH')),
    add constraint issue_compensations_cash_check check (
        case when method = 'CASH'
             then recipient_name is not null and length(btrim(recipient_name)) > 0
                  and transfer_reference is null and proof_attachment_id is null
             else recipient_name is null end);
