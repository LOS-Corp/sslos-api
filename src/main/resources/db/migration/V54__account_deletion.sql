-- TK-21: khách tự xóa tài khoản. Không xóa dòng users (đơn, thanh toán, ví, nhật ký còn trỏ tới) mà ẩn danh hóa và ghi mốc này.
-- deleted_at khác null = đã xóa, khác với tài khoản bị khóa thường (LOCKED / DISABLED, deleted_at null).
-- CHECK giữ tài khoản đã xóa luôn ở DISABLED: không đường nào mở lại được, kể cả sửa thẳng status.
alter table users add column deleted_at timestamptz;
alter table users add constraint ck_users_deleted_disabled check (deleted_at is null or status = 'DISABLED');
