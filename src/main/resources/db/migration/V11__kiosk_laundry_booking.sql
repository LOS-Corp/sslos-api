-- Gửi giặt hộ ngay tại kiosk (khách vãng lai, không cần app): đơn LAUNDRY nay có thể thuộc kênh KIOSK.
-- V1 chỉ cho giặt hộ đặt qua app: CHECK (channel = 'APP' OR service <> 'LAUNDRY'), tên do PostgreSQL tự đặt
-- (thường là orders_check1), nên tìm theo nội dung. Khách vãng lai vẫn theo CHECK (channel = 'KIOSK' OR customer_id IS NOT NULL).
DO $$
DECLARE
    c record;
BEGIN
    FOR c IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = 'orders'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%''APP''%'
          AND pg_get_constraintdef(oid) LIKE '%''LAUNDRY''%'
    LOOP
        EXECUTE format('ALTER TABLE orders DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;
