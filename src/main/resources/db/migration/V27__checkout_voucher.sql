-- Mã giảm giá thưởng check-out (quyết định 04/12/2026): khách giặt / sấy xong ra kiosk quét lại QR đơn, xác nhận đã lấy
-- hết đồ và lồng máy đã sạch thì nhận một mã giảm (mặc định 5.000đ) cho lần sau. Mã không gắn người nhận: ai có mã
-- đều dùng được một lần, trước khi đơn mới trả đồng nào. Nhân viên ghi nhận đồ bỏ quên của đơn đã nhận mã thì mã chưa
-- dùng bị thu hồi. Hết hạn tính theo expires_at (không có trạng thái riêng).

create table vouchers (
    id              uuid primary key,
    code            varchar(16)  not null unique,
    amount          bigint       not null check (amount > 0),
    status          varchar(10)  not null default 'ISSUED' check (status in ('ISSUED', 'USED', 'REVOKED')),
    source          varchar(16)  not null default 'CHECKOUT' check (source in ('CHECKOUT')),
    -- Đơn được thưởng (mỗi đơn tối đa một mã thưởng check-out).
    source_order_id uuid references orders (id),
    customer_id     uuid references users (id),
    phone           varchar(16),
    issued_at       timestamptz  not null,
    expires_at      timestamptz  not null,
    used_order_id   uuid references orders (id),
    used_at         timestamptz,
    revoked_at      timestamptz,
    revoke_reason   varchar(255),
    created_at      timestamptz  not null default now(),
    updated_at      timestamptz  not null default now(),
    version         bigint       not null default 0,
    check (status <> 'USED' or (used_order_id is not null and used_at is not null)),
    check (status <> 'REVOKED' or revoked_at is not null)
);
create unique index ux_vouchers_checkout_order on vouchers (source_order_id) where source = 'CHECKOUT';
create index ix_vouchers_customer on vouchers (customer_id) where customer_id is not null;
create index ix_vouchers_issued on vouchers (issued_at desc);

-- Giảm giá ở cấp đơn: giá từng lượt giữ nguyên giá niêm yết; total_amount = tổng giá lượt (và phút mua thêm) - giảm.
alter table orders add column discount_amount bigint not null default 0 check (discount_amount >= 0);
alter table orders add column voucher_id uuid references vouchers (id);

alter table store_settings add column checkout_reward_enabled boolean not null default true;
alter table store_settings add column checkout_reward_vnd bigint not null default 5000 check (checkout_reward_vnd > 0);
alter table store_settings add column voucher_valid_days integer not null default 30 check (voucher_valid_days > 0);
alter table store_settings add column voucher_min_order_vnd bigint not null default 10000
    check (voucher_min_order_vnd >= 0);

alter table notifications drop constraint if exists notifications_type_check;
alter table notifications add constraint notifications_type_check
    check (type in ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'REFUND_ISSUED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED', 'UNLOAD_ENDING',
                    'VOUCHER_ISSUED'));
