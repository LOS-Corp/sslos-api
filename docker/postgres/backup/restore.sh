#!/bin/sh
# Khôi phục thật: thay toàn bộ cơ sở dữ liệu đang chạy bằng một bản sao lưu. Dữ liệu sau thời điểm sao lưu sẽ mất.
# Dừng backend trước (docker compose -f docker-compose.deploy.yml stop backend), khôi phục, rồi bật lại.
#
#   docker compose -f docker-compose.deploy.yml exec -e CONFIRM=yes postgres-backup sh /usr/local/bin/restore.sh sslos-20261222-0240.dump
set -eu

DIR=/backups
if [ -z "${1:-}" ]; then
    echo "Cần tên bản sao lưu, ví dụ: restore.sh sslos-20261222-0240.dump. Các bản đang có:"
    ls -1t "$DIR"/sslos-*.dump 2>/dev/null | head -n 14
    exit 1
fi
file="$DIR/$(basename "$1")"
if [ ! -f "$file" ]; then echo "Không thấy $file"; exit 1; fi
if [ "${CONFIRM:-}" != "yes" ]; then
    echo "Lệnh này XÓA dữ liệu hiện tại của $PGDATABASE và nạp lại từ $(basename "$file")."
    echo "Chạy lại với -e CONFIRM=yes khi đã dừng backend."
    exit 1
fi
others=$(psql -At -c "select count(*) from pg_stat_activity where datname = current_database() and pid <> pg_backend_pid() and usename = current_user")
if [ "$others" != "0" ]; then echo "Còn $others kết nối tới $PGDATABASE: dừng backend rồi chạy lại."; exit 1; fi
pg_restore --clean --if-exists --no-owner --exit-on-error --dbname="$PGDATABASE" "$file"
echo "Đã khôi phục $PGDATABASE từ $(basename "$file"). Bật lại backend."
