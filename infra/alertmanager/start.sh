#!/bin/sh
# Alertmanager không đọc biến môi trường trong file cấu hình, nên điền vào trước khi chạy.
set -eu
umask 077
printf '%s' "$SMTP_PASSWORD" > /tmp/smtp-password
printf '%s' "$ALERT_CHAT_URL" > /tmp/chat-url
text=$(cat /etc/alertmanager/template.yml)
[ -n "$ALERT_CHAT_URL" ] || text=$(printf '%s\n' "$text" | sed '/# chat:/,$d')
fill() { text=$(printf '%s' "$text" | awk -v key="@$1@" -v value="$2" '{ while (i = index($0, key)) $0 = substr($0, 1, i - 1) value substr($0, i + length(key)); print }'); }
fill SMTP_HOST "$SMTP_HOST"
fill SMTP_FROM "$SMTP_FROM"
fill SMTP_TLS "$SMTP_TLS"
fill SMTP_USER "$SMTP_USER"
fill ALERT_EMAIL "$ALERT_EMAIL"
printf '%s\n' "$text" > /tmp/alertmanager.yml
exec /bin/alertmanager --config.file=/tmp/alertmanager.yml --storage.path=/alertmanager --cluster.listen-address=
