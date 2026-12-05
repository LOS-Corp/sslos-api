-- Khách tự đổi máy cho lượt chưa chạy (app / web / kiosk):
--   * BROKEN (máy bị hư): miễn phí, sang máy cùng loại cùng giá hoặc rẻ hơn (hoàn chênh); tự tạo ticket cho máy cũ.
--   * UPSIZE (muốn máy lớn hơn): sang máy tải trọng lớn hơn, trả phần chênh (phiếu thu MACHINE_UPGRADE); tiền về mới
--     chuyển máy, máy không còn trống lúc đó thì hoàn phần chênh.
CREATE TABLE machine_switches (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id          UUID        NOT NULL REFERENCES orders (id),
    order_leg_id      UUID        NOT NULL REFERENCES order_legs (id),
    reason            VARCHAR(8)  NOT NULL CHECK (reason IN ('BROKEN', 'UPSIZE')),
    from_machine_id   UUID        NOT NULL REFERENCES machines (id),
    to_machine_id     UUID        NOT NULL REFERENCES machines (id),
    price_diff        BIGINT      NOT NULL DEFAULT 0,
    status            VARCHAR(16) NOT NULL DEFAULT 'APPLIED'
                      CHECK (status IN ('PENDING_PAYMENT', 'APPLIED', 'EXPIRED', 'FAILED')),
    payment_intent_id UUID REFERENCES payment_intents (id),
    kiosk_id          UUID REFERENCES kiosks (id),
    requested_by      UUID REFERENCES users (id),
    note              VARCHAR(255),
    applied_at        TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_machine_switches_leg ON machine_switches (order_leg_id, created_at);
CREATE UNIQUE INDEX ux_machine_switches_intent ON machine_switches (payment_intent_id) WHERE payment_intent_id IS NOT NULL;

ALTER TABLE payment_intents DROP CONSTRAINT IF EXISTS payment_intents_purpose_check;
ALTER TABLE payment_intents ADD CONSTRAINT payment_intents_purpose_check
    CHECK (purpose IN ('DEPOSIT', 'FULL', 'BALANCE', 'DRYER_EXTENSION', 'LAUNDRY_MINIMUM', 'LAUNDRY_BALANCE',
                       'STORAGE_FEE', 'MACHINE_UPGRADE'));
