#!/bin/sh
# Sao lưu tự động của LaundryOS (dịch vụ postgres-backup trong docker-compose.deploy.yml).
#
# Mỗi BACKUP_EVERY_HOURS giờ (mặc định 24) ghi vào /backups:
#   sslos-YYYYMMDD-HHMM.dump       toàn bộ cơ sở dữ liệu, định dạng custom của pg_dump (khôi phục bằng pg_restore)
#   uploads-YYYYMMDD-HHMM.tgz      ảnh tải lên, khi volume backend_uploads được gắn ở /uploads và có tệp
# Chỉ giữ BACKUP_KEEP bản mới nhất mỗi loại (mặc định 14). Bản dump được đọc lại bằng pg_restore --list trước khi nhận.
#
# Không hẹn theo giờ cố định: cứ 10 phút xem bản mới nhất đã quá hạn chưa. Máy chủ tắt qua đêm thì bật lên là có bản
# mới trong 10 phút, không phải chờ tới đêm sau.
set -u

DIR=/backups
UPLOADS=/uploads
KEEP="${BACKUP_KEEP:-14}"
EVERY_MIN=$(( ${BACKUP_EVERY_HOURS:-24} * 60 ))

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*"; }

# Còn bản dump mới hơn EVERY_MIN phút thì chưa tới hạn.
due() { [ -z "$(find "$DIR" -maxdepth 1 -name 'sslos-*.dump' -mmin "-$EVERY_MIN" 2>/dev/null | head -n 1)" ]; }

# Giữ KEEP tệp mới nhất khớp mẫu $1 trong /backups, xóa các tệp cũ hơn.
prune() {
    ls -1t "$DIR"/$1 2>/dev/null | tail -n "+$((KEEP + 1))" | while read -r old; do
        rm -f -- "$old" && log "xóa bản cũ $(basename "$old")"
    done
}

backup() {
    stamp=$(date +%Y%m%d-%H%M)
    part="$DIR/.sslos-$stamp.dump.part"
    if ! pg_dump --format=custom --file="$part"; then log "LỖI: pg_dump thất bại"; rm -f -- "$part"; return 1; fi
    if ! pg_restore --list "$part" >/dev/null; then log "LỖI: bản dump không đọc lại được"; rm -f -- "$part"; return 1; fi
    mv "$part" "$DIR/sslos-$stamp.dump"
    log "đã sao lưu sslos-$stamp.dump ($(du -h "$DIR/sslos-$stamp.dump" | cut -f1))"
    if [ -d "$UPLOADS" ] && [ -n "$(ls -A "$UPLOADS" 2>/dev/null)" ]; then
        upart="$DIR/.uploads-$stamp.tgz.part"
        if tar czf "$upart" -C "$UPLOADS" .; then
            mv "$upart" "$DIR/uploads-$stamp.tgz"
            log "đã sao lưu uploads-$stamp.tgz ($(du -h "$DIR/uploads-$stamp.tgz" | cut -f1))"
        else
            log "LỖI: nén ảnh tải lên thất bại"; rm -f -- "$upart"
        fi
    fi
    prune 'sslos-*.dump'
    prune 'uploads-*.tgz'
}

mkdir -p "$DIR"
log "sao lưu mỗi ${BACKUP_EVERY_HOURS:-24} giờ, giữ $KEEP bản, thư mục $DIR"
while true; do
    if due; then backup || log "thử lại sau 10 phút"; fi
    sleep 600
done
