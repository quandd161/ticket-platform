#!/bin/sh
# Chạy một lần lúc tạo database: cho bản sao nối vào. Bản sao chép luôn file này nên cũng nhận được bản sao khác sau khi lên làm chủ.
set -e
echo "host replication all all scram-sha-256" >> "$PGDATA/pg_hba.conf"
psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "CREATE EXTENSION IF NOT EXISTS pg_stat_statements"
