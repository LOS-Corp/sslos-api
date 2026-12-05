-- Quy trình giặt hộ rõ từng bước (Khách gửi đồ -> đóng cửa / xác nhận -> nhân viên tiếp nhận -> mở tủ lấy đồ -> cân ->
-- tính tiền -> giặt -> sấy -> ủi (nếu khách chọn) -> gấp -> cất vào tủ -> báo khách):
--  * accepted_by / accepted_at: nhân viên nhận xử lý đơn.
--  * processing_step thêm IRONING (ủi, dịch vụ thêm).
ALTER TABLE laundry_jobs ADD COLUMN accepted_by UUID REFERENCES users (id);
ALTER TABLE laundry_jobs ADD COLUMN accepted_at TIMESTAMPTZ;

DO $$
DECLARE
    c record;
BEGIN
    FOR c IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = 'laundry_jobs'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%processing_step%'
    LOOP
        EXECUTE format('ALTER TABLE laundry_jobs DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;
ALTER TABLE laundry_jobs ADD CONSTRAINT laundry_jobs_processing_step_check
    CHECK (processing_step IN ('WASHING', 'DRYING', 'IRONING', 'FOLDING'));
