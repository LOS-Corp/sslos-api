-- Kiosk chỉ có khóa qua ghép bằng mã 6 số; không còn "đổi khóa". Tạo kiosk = chưa có khóa (chưa ghép); thu hồi khóa =
-- xóa khóa, kiosk về màn ghép. Kiosk đang có khóa không ghép được nữa cho tới khi thu hồi.
ALTER TABLE kiosks ALTER COLUMN api_key_hash DROP NOT NULL;
