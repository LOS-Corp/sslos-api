-- UAT G38: đơn giặt hộ giữ bảng giá và phí lưu tủ của lúc đặt. Đơn đang có lấy giá tại lúc nâng cấp.
ALTER TABLE laundry_jobs ADD COLUMN storage_fee_per_day BIGINT NOT NULL DEFAULT 0 CHECK (storage_fee_per_day >= 0);
UPDATE laundry_jobs SET storage_fee_per_day = coalesce((SELECT laundry_storage_fee_per_day FROM store_settings LIMIT 1), 0);

CREATE TABLE laundry_job_prices (
    order_id      UUID         NOT NULL REFERENCES laundry_jobs (order_id) ON DELETE CASCADE,
    price_item_id UUID         NOT NULL REFERENCES laundry_price_items (id),
    code          VARCHAR(30)  NOT NULL,
    name          VARCHAR(120) NOT NULL,
    category      VARCHAR(12)  NOT NULL,
    unit_price    BIGINT       NOT NULL,
    display_order INTEGER      NOT NULL,
    base          BOOLEAN      NOT NULL,
    PRIMARY KEY (order_id, price_item_id)
);
INSERT INTO laundry_job_prices (order_id, price_item_id, code, name, category, unit_price, display_order, base)
SELECT j.order_id, p.id, p.code, p.name, p.category, p.unit_price, p.display_order, p.base
FROM laundry_jobs j CROSS JOIN laundry_price_items p
WHERE p.active AND j.stage IN ('AWAITING_DROP_OFF', 'DROPPED_OFF', 'RECEIVED', 'QUOTED');

-- UAT G22: chủ bấm "Nhận xử lý" trước khi chuyển khoản; từ lúc đó khách không hủy được.
ALTER TABLE wallet_withdrawals ADD COLUMN processing_at TIMESTAMPTZ;
