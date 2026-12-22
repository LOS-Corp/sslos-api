-- TK-29, chính sách lưu trữ: lịch sử đăng nhập giữ 180 ngày rồi DataRetentionJob dọn mỗi đêm. Trigger của V7 cấm mọi lệnh xóa
-- nên thay bằng trigger chỉ cho xóa dòng đã quá 180 ngày. Lịch sử trong 180 ngày vẫn bất biến: không sửa, không xóa được;
-- dòng cũ hơn cũng không sửa được. Không có đường tắt nào khác (biến phiên, role).
-- Mốc tính bằng now() của DB; job dùng cùng biểu thức trong cùng câu lệnh nên hai bên không lệch đồng hồ.
create function guard_login_events() returns trigger
    language plpgsql as
$$
begin
    if tg_op = 'DELETE' and old.occurred_at < now() - interval '180 days' then
        return old;
    end if;
    raise exception '% is append-only for 180 days', tg_table_name using errcode = '55000';
end;
$$;

drop trigger trg_login_events_append_only on login_events;
create trigger trg_login_events_append_only
    before update or delete on login_events
    for each row execute function guard_login_events();
