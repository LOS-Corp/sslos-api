-- Mã cũ của phiếu thu sau khi khách đổi cổng hoặc bấm "Thanh toán lại" (UAT G20): tiền về theo mã cũ vẫn tìm được đúng đơn.
CREATE TABLE payment_intent_old_codes (
    order_code        BIGINT PRIMARY KEY,
    payment_intent_id UUID        NOT NULL REFERENCES payment_intents (id) ON DELETE CASCADE,
    gateway           VARCHAR(10),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_payment_intent_old_codes_intent ON payment_intent_old_codes (payment_intent_id);
