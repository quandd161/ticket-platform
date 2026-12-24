#!/bin/sh
# Bảng "cụm nào đang ghi ở vùng nào" lúc ban đầu. Nằm trong container, để scripts/region.sh sửa từng vùng một.
mkdir -p /etc/nginx/cells
[ -f /etc/nginx/cells/writers.map ] || printf '1 vn;\n2 eu;\n' > /etc/nginx/cells/writers.map
