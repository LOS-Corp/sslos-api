-- Giặt hộ chạy trên máy giặt / máy sấy thật: ở bước Giặt / Sấy nhân viên chọn một máy, hệ thống giữ máy (khách tự phục
-- vụ không đặt trùng được) và gửi AUTHORIZE_START; nhân viên bỏ đồ vào rồi bấm START trên máy. Bo báo STARTED / xong /
-- lỗi thì lượt chạy cập nhật theo.
--  * machine_reservations.kind thêm LAUNDRY_JOB (khoảng giữ máy cho đơn giặt hộ).
--  * laundry_machine_runs: mỗi lần chạy máy của một đơn giặt hộ; authorization_id = commandId của AUTHORIZE_START.

DO $$
DECLARE
    c record;
BEGIN
    FOR c IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = 'machine_reservations'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%ORDER_LEG%'
    LOOP
        EXECUTE format('ALTER TABLE machine_reservations DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;
ALTER TABLE machine_reservations ADD CONSTRAINT machine_reservations_kind_check
    CHECK (kind IN ('ORDER_LEG', 'MAINTENANCE', 'LAUNDRY_JOB'));

CREATE TABLE laundry_machine_runs (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id         UUID         NOT NULL REFERENCES laundry_jobs (order_id) ON DELETE CASCADE,
    step             VARCHAR(10)  NOT NULL CHECK (step IN ('WASHING', 'DRYING')),
    machine_id       UUID         NOT NULL REFERENCES machines (id),
    reservation_id   UUID REFERENCES machine_reservations (id),
    authorization_id UUID         NOT NULL UNIQUE,
    status           VARCHAR(12)  NOT NULL DEFAULT 'AUTHORIZED'
                     CHECK (status IN ('AUTHORIZED',   -- đã mở quyền chạy, chờ nhân viên bấm START trên máy
                                       'RUNNING',      -- máy báo đang chạy
                                       'DONE',         -- máy chạy xong
                                       'FAILED',       -- máy từ chối / báo lỗi / hết thời gian bấm START
                                       'CANCELLED')),  -- nhân viên hủy
    cycle_minutes    INTEGER      NOT NULL CHECK (cycle_minutes > 0),
    authorized_until TIMESTAMPTZ  NOT NULL,
    started_at       TIMESTAMPTZ,
    expected_end_at  TIMESTAMPTZ,
    finished_at      TIMESTAMPTZ,
    failure_reason   VARCHAR(255),
    created_by       UUID REFERENCES users (id),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version          BIGINT       NOT NULL DEFAULT 0
);
-- Một đơn chỉ có một lượt chạy đang mở.
CREATE UNIQUE INDEX ux_laundry_machine_runs_open ON laundry_machine_runs (order_id)
    WHERE status IN ('AUTHORIZED', 'RUNNING');
CREATE INDEX ix_laundry_machine_runs_machine_open ON laundry_machine_runs (machine_id)
    WHERE status IN ('AUTHORIZED', 'RUNNING');
CREATE INDEX ix_laundry_machine_runs_order ON laundry_machine_runs (order_id, created_at);
