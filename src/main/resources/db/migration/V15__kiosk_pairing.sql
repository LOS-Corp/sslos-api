-- Ghép kiosk bằng mã ngắn (kiểu đăng nhập TV): kiosk chưa cài tự xin một mã 6 số và hiện trên màn hình; Quản trị viên
-- nhập mã đó trên trang quản lý và chọn kiosk. Backend cấp khóa mới cho kiosk đó, kiosk hỏi lại bằng poll token và
-- nhận khóa đúng một lần. Không ai phải gõ khóa dài trên màn hình kiosk.
CREATE TABLE kiosk_pairings (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code            VARCHAR(6)  NOT NULL CHECK (code ~ '^[0-9]{6}$'),
    -- SHA-256 hex của poll token (chỉ kiosk xin mã giữ bản gốc).
    poll_token_hash VARCHAR(64) NOT NULL,
    status          VARCHAR(10) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'APPROVED', 'CLAIMED')),
    kiosk_id        UUID REFERENCES kiosks (id) ON DELETE CASCADE,
    -- Khóa gốc chờ kiosk lấy; xóa ngay khi kiosk nhận (tối đa đến expires_at).
    issued_key      VARCHAR(80),
    expires_at      TIMESTAMPTZ NOT NULL,
    approved_at     TIMESTAMPTZ,
    claimed_at      TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Mã chưa duyệt không trùng nhau (mã đã duyệt / đã nhận được dọn theo hạn).
CREATE UNIQUE INDEX ux_kiosk_pairings_pending_code ON kiosk_pairings (code) WHERE status = 'PENDING';
CREATE INDEX ix_kiosk_pairings_expires ON kiosk_pairings (expires_at);
