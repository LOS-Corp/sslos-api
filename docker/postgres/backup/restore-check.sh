#!/bin/sh
# Khôi phục thử: nạp một bản sao lưu vào cơ sở dữ liệu tạm, so số bảng và số dòng vài bảng chính với cơ sở dữ liệu
# đang chạy, rồi xóa cơ sở dữ liệu tạm. Không chạm cơ sở dữ liệu đang chạy. Dùng để chứng minh bản sao lưu dùng được.
#
#   docker compose -f docker-compose.deploy.yml exec postgres-backup sh /usr/local/bin/restore-check.sh
#   docker compose -f docker-compose.deploy.yml exec postgres-backup sh /usr/local/bin/restore-check.sh sslos-20261222-0240.dump
set -eu

DIR=/backups
file="${1:-}"
if [ -z "$file" ]; then file=$(ls -1t "$DIR"/sslos-*.dump 2>/dev/null | head -n 1); else file="$DIR/$(basename "$file")"; fi
if [ -z "$file" ] || [ ! -f "$file" ]; then echo "Không thấy bản sao lưu trong $DIR"; exit 1; fi

tmpdb="restore_check_$(date +%H%M%S)"
echo "Bản sao lưu: $(basename "$file") ($(du -h "$file" | cut -f1))"
createdb "$tmpdb"
trap 'dropdb --if-exists "$tmpdb"' EXIT
pg_restore --no-owner --exit-on-error --dbname="$tmpdb" "$file"

count() { psql -At -d "$1" -c "$2"; }
tables="select count(*) from information_schema.tables where table_schema = 'public'"
echo "Số bảng: bản khôi phục $(count "$tmpdb" "$tables"), đang chạy $(count "$PGDATABASE" "$tables")"
for t in users orders payments machines flyway_schema_history; do
    echo "  $t: bản khôi phục $(count "$tmpdb" "select count(*) from $t") dòng, đang chạy $(count "$PGDATABASE" "select count(*) from $t") dòng"
done
echo "Khôi phục thử đạt. Cơ sở dữ liệu tạm $tmpdb được xóa khi lệnh kết thúc."
