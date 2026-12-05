-- LaundryOS · V8
-- 1. Giặt hộ qua tủ locker: bước đang làm trong giai đoạn PROCESSING (giặt / sấy / gấp) để khách và nhân viên theo dõi.
-- 2. Khách báo lỗi máy / sự cố dịch vụ; nhân viên tiếp nhận và trả lời.
-- 3. Loại thông báo mới cho báo lỗi.

ALTER TABLE laundry_jobs
    ADD COLUMN processing_step VARCHAR(10)
        CHECK (processing_step IN ('WASHING', 'DRYING', 'FOLDING'));

CREATE TABLE issue_reports (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    reporter_id   UUID         NOT NULL REFERENCES users (id),
    category      VARCHAR(16)  NOT NULL
                  CHECK (category IN ('MACHINE_ERROR', 'PAYMENT', 'LOCKER', 'LAUNDRY', 'SERVICE', 'OTHER')),
    machine_id    UUID REFERENCES machines (id),
    order_id      UUID REFERENCES orders (id),
    description   VARCHAR(1000) NOT NULL,
    status        VARCHAR(12)  NOT NULL DEFAULT 'OPEN'
                  CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'REJECTED')),
    response      VARCHAR(1000),
    handled_by    UUID REFERENCES users (id),
    resolved_at   TIMESTAMPTZ,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version       BIGINT       NOT NULL DEFAULT 0,
    CHECK (status NOT IN ('RESOLVED', 'REJECTED') OR response IS NOT NULL)
);
CREATE INDEX ix_issue_reports_open ON issue_reports (created_at) WHERE status IN ('OPEN', 'IN_PROGRESS');
CREATE INDEX ix_issue_reports_reporter ON issue_reports (reporter_id, created_at DESC);
CREATE INDEX ix_issue_reports_machine ON issue_reports (machine_id) WHERE machine_id IS NOT NULL;

ALTER TABLE notifications DROP CONSTRAINT IF EXISTS notifications_type_check;
ALTER TABLE notifications ADD CONSTRAINT notifications_type_check
    CHECK (type IN ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'REFUND_ISSUED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED'));
