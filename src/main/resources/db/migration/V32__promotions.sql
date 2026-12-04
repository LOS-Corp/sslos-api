-- Mã khuyến mãi do chủ cửa hàng tạo (quyết định 04/12/2026), song song với mã thưởng check-out (bảng vouchers):
--   * Chủ cửa hàng tự đặt mã (vd. KHAITRUONG), giảm theo số tiền cố định hoặc theo % (có thể đặt mức giảm tối đa).
--   * Có hiệu lực trong khoảng ngày [starts_at, ends_at), giới hạn tổng số lượt (null = không giới hạn) và số lượt mỗi
--     khách (theo tài khoản hoặc số điện thoại của đơn), đơn tối thiểu; tạm dừng / bật lại được.
--   * Nhập ở cùng ô mã giảm giá trên app / web / kiosk; mỗi đơn chỉ một mã (mã thưởng hoặc mã khuyến mãi).
--   * Mỗi đơn dùng mã là một dòng promotion_redemptions. Bỏ mã, hoặc đơn hủy mà được trả mã, thì xoá dòng đó (trả lượt).
--   * Mã thưởng check-out giữ tiền tố SACH; mã khuyến mãi không được bắt đầu bằng SACH để hai loại không trùng nhau.

create table promotions (
    id                 uuid primary key,
    code               varchar(16)  not null unique,
    name               varchar(80)  not null,
    discount_type      varchar(8)   not null check (discount_type in ('AMOUNT', 'PERCENT')),
    amount_vnd         bigint check (amount_vnd > 0),
    percent            integer check (percent between 1 and 100),
    max_discount_vnd   bigint check (max_discount_vnd > 0),
    min_order_vnd      bigint       not null default 0 check (min_order_vnd >= 0),
    starts_at          timestamptz  not null,
    ends_at            timestamptz  not null,
    max_uses           integer check (max_uses > 0),
    per_customer_limit integer      not null default 1 check (per_customer_limit > 0),
    active             boolean      not null default true,
    created_by         uuid references users (id),
    created_at         timestamptz  not null default now(),
    updated_at         timestamptz  not null default now(),
    version            bigint       not null default 0,
    check (code !~ '^SACH'),
    check (ends_at > starts_at),
    check ((discount_type = 'AMOUNT' and amount_vnd is not null and percent is null and max_discount_vnd is null)
        or (discount_type = 'PERCENT' and percent is not null and amount_vnd is null))
);

create table promotion_redemptions (
    id              uuid primary key,
    promotion_id    uuid        not null references promotions (id),
    order_id        uuid        not null unique references orders (id),
    customer_id     uuid references users (id),
    phone           varchar(16),
    discount_amount bigint      not null check (discount_amount > 0),
    redeemed_at     timestamptz not null
);
create index ix_promotion_redemptions_promotion on promotion_redemptions (promotion_id);
create index ix_promotion_redemptions_customer on promotion_redemptions (promotion_id, customer_id)
    where customer_id is not null;
create index ix_promotion_redemptions_phone on promotion_redemptions (promotion_id, phone) where phone is not null;

alter table orders add column promotion_id uuid references promotions (id);
alter table orders add constraint orders_single_discount_code check (voucher_id is null or promotion_id is null);
