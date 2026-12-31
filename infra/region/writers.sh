#!/bin/sh
# Bảng "cụm nào đang ghi ở vùng nào" lúc ban đầu. Nằm trong container, để scripts/region.sh sửa từng vùng một.
mkdir -p /etc/nginx/cells
[ -f /etc/nginx/cells/writers.map ] || printf '1 vn;\n2 eu;\n' > /etc/nginx/cells/writers.map
# Bằng `cpus` của edge trong compose.regions.yaml. `auto` đếm CPU của cả máy: 8 worker tranh nhau 1 CPU. Số kết nối và số file tính theo từng worker nên phải nâng theo.
sed -i 's/^worker_processes .*/worker_processes 1; worker_rlimit_nofile 65536;/; s/worker_connections .*/worker_connections 32768;/' /etc/nginx/nginx.conf
