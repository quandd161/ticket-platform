#!/bin/sh
# Chạy Redis với maxmemory = nửa RAM của container (ADR-0027). Tính từ mem_limit để không bao giờ lệch với nó.
# Nửa còn lại dành cho lúc ghi lại AOF: Redis fork, và mỗi trang nhớ bị sửa trong lúc đó tồn tại hai bản. Đo được 60% là đã bị giết.
set -eu
limit=$(cat /sys/fs/cgroup/memory.max 2>/dev/null || cat /sys/fs/cgroup/memory/memory.limit_in_bytes 2>/dev/null || echo max)
case $limit in max | 9223372036854771712) echo "Container Redis phải có mem_limit" >&2; exit 1 ;; esac
# noeviction: kho, hold và hàng đợi nằm ở đây, xoá bớt để lấy chỗ là mất vé của khách.
# save "": đã có AOF. RDB chỉ thêm một lần fork, và fork hỏng thì Redis từ chối mọi lệnh ghi (stop-writes-on-bgsave-error).
exec docker-entrypoint.sh redis-server --maxmemory "$((limit / 2))" --maxmemory-policy noeviction --save "" "$@"
