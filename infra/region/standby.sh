#!/bin/sh
# Khởi động một Postgres làm bản sao: chưa có dữ liệu thì chép toàn bộ từ chủ (PRIMARY_HOST, PRIMARY_PORT), rồi theo WAL. Đã có thì chạy tiếp với vai trò cũ.
set -e
export PGPASSWORD="$POSTGRES_PASSWORD"
while [ ! -s "$PGDATA/PG_VERSION" ]; do
  rm -rf "${PGDATA:?}"/*
  copy="pg_basebackup -h $PRIMARY_HOST -p ${PRIMARY_PORT:-5432} -U $POSTGRES_USER -D $PGDATA --checkpoint=fast -X stream -R -S standby"
  $copy -C 2>/tmp/copy.log || { rm -rf "${PGDATA:?}"/*; $copy; } || sleep 1   # lần sau thì slot đã có sẵn, không tạo lại được
done
chmod 700 "$PGDATA"
exec postgres "$@"
