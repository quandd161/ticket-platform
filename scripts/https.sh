#!/usr/bin/env bash
# HTTPS cho gateway của bản tách service (ADR-0035). Chạy ./gradlew bootJar trước, dừng `app` trước (chung cổng).
#   up        dựng bản tách kèm HTTPS. Mặc định chỉ máy này vào được; HTTPS_BIND=0.0.0.0 trong .env thì điện thoại cùng mạng cũng vào được.
#             Không có tên miền: dùng CA của riêng máy này, tự làm lại chứng chỉ khi sắp hết hạn hoặc máy đổi IP.
#             HTTPS_DOMAIN=...: gateway tự xin và tự gia hạn ở Let's Encrypt; cần cổng 80 và 443 mở ra internet.
#   status    địa chỉ, người cấp, hạn chứng chỉ
#   secrets   in các khoá còn thiếu trong .env:  scripts/https.sh secrets >> .env
#   down      bỏ HTTPS, bản tách vẫn chạy
set -euo pipefail
cd "$(dirname "$0")/.."
# Biến đặt lúc gọi thắng .env, như docker compose
[ ! -f .env ] || while IFS='=' read -r k v; do [ -n "${!k+x}" ] || printf -v "$k" '%s' "$v"; done < <(grep -E '^[A-Z][A-Z0-9_]*=' .env | grep -vE '^(UID|GID)=')
export HTTPS_CERT_DIR=${HTTPS_CERT_DIR:-./infra/gateway/tls}
CA_DIR=${HTTPS_CA_DIR:-./infra/gateway/tls-ca} BIND=${HTTPS_BIND:-127.0.0.1} PORT=${HTTPS_PORT:-8443} REDIRECT=${HTTPS_REDIRECT_PORT:-8088} DOMAIN=${HTTPS_DOMAIN:-}
SECRETS="JWT_SECRET QUEUE_PASS_SECRET PAYMENT_WEBHOOK_SECRET TWO_FACTOR_KEY INTERNAL_TOKEN"
cert=$HTTPS_CERT_DIR/fullchain.pem key=$HTTPS_CERT_DIR/privkey.pem ca=$HTTPS_CERT_DIR/ca.crt
dc() { docker compose -f compose.yaml -f compose.https.yaml --profile split "$@"; }
# Địa chỉ để máy khác gọi tới: HTTPS_BIND nếu là một địa chỉ cụ thể, không thì địa chỉ máy này dùng để ra mạng (connect của UDP không gửi gói nào)
lan_ip() { case "$BIND" in 0.0.0.0 | 127.*) ;; *) echo "$BIND"; return ;; esac; python3 -c 'import socket; s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.connect(("192.0.2.1", 9)); print(s.getsockname()[0])' 2>/dev/null || echo 127.0.0.1; }

make_ca() {
  [ -f "$CA_DIR/ca.key" ] && [ -f "$ca" ] && openssl x509 -checkend $((400 * 86400)) -noout -in "$ca" >/dev/null && return
  mkdir -p "$CA_DIR"; chmod 700 "$CA_DIR"
  # Ai cài CA này là tin nó. Giới hạn vào địa chỉ mạng riêng và tên .local: lộ ca.key cũng không giả được trang ngân hàng của họ
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1825 -sha256 -keyout "$CA_DIR/ca.key" -out "$ca" 2>/dev/null \
    -subj "/CN=Ticketing dev CA ($(hostname -s), $(date +%F))" -addext "basicConstraints=critical,CA:TRUE,pathlen:0" -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -addext "nameConstraints=critical,permitted;DNS:localhost,permitted;DNS:local,permitted;IP:127.0.0.0/255.0.0.0,permitted;IP:10.0.0.0/255.0.0.0,permitted;IP:172.16.0.0/255.240.0.0,permitted;IP:192.168.0.0/255.255.0.0"
  chmod 600 "$CA_DIR/ca.key"; rm -f "$cert"
}
# @return 0 nếu đã làm chứng chỉ mới
make_cert() {
  local ip name request; ip=$(lan_ip) name=$(hostname -s | tr '[:upper:]' '[:lower:]').local
  mkdir -p "$HTTPS_CERT_DIR"; make_ca
  [ -f "$cert" ] && openssl x509 -checkend $((30 * 86400)) -noout -in "$cert" >/dev/null && openssl x509 -checkip "$ip" -noout -in "$cert" | grep -q "does match" && return 1
  request=$(mktemp)
  # iPhone không nhận chứng chỉ dài hơn 825 ngày
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout "$key.new" -out "$request" -subj "/CN=$name" 2>/dev/null
  openssl x509 -req -in "$request" -CA "$ca" -CAkey "$CA_DIR/ca.key" -days 365 -sha256 -out "$cert.new" 2>/dev/null -extfile <(printf '%s\n' "basicConstraints=critical,CA:FALSE" \
    "keyUsage=critical,digitalSignature" "extendedKeyUsage=serverAuth" "subjectAltName=DNS:localhost,DNS:$name,IP:127.0.0.1,IP:$ip")
  rm -f "$request"
  openssl verify -CAfile "$ca" "$cert.new" >/dev/null || { echo "Địa chỉ $ip không thuộc mạng riêng nên CA của máy này không ký được. Đặt HTTPS_DOMAIN." >&2; exit 1; }
  chmod 600 "$key.new"; mv "$key.new" "$key"; mv "$cert.new" "$cert"
}
# Bắt tay thật với cổng đang mở, in chứng chỉ nhận được
served() { local at=$BIND; [ "$at" != 0.0.0.0 ] || at=127.0.0.1; timeout 5 openssl s_client -connect "$at:$PORT" -servername "${DOMAIN:-localhost}" </dev/null 2>/dev/null | openssl x509 2>/dev/null; }
# nginx nạp lại xong sau một lát: chờ tới khi nó đưa ra đúng chứng chỉ mới
ready() { local got; got=$(served) && { [ -n "$DOMAIN" ] || [ "$got" = "$(openssl x509 -in "$cert")" ]; }; }

status() {
  local got url
  got=$(served) || { echo "HTTPS chưa mở ở cổng $PORT."; dc logs --no-log-prefix --tail 40 gateway 2>&1 | grep -E '^https:|acme|\[(emerg|error)\]' | tail -5 || true; return 1; }
  url=https://${DOMAIN:-$(case "$BIND" in 127.*) echo localhost ;; *) lan_ip ;; esac)}; [ "$PORT" = 443 ] || url=$url:$PORT
  echo "Trang mua vé: $url/   Soát vé: $url/gate.html"
  openssl x509 -noout -issuer -enddate <<<"$got" | sed 's/^issuer=/Người cấp: /; s/^notAfter=/Hết hạn: /'
  [ -z "$DOMAIN" ] || return 0
  echo "Trình duyệt chỉ tin sau khi máy đó cài CA này (docs/huong-dan.md, mục HTTPS). Dấu vân tay để so lúc cài:"
  openssl x509 -noout -fingerprint -sha256 -in "$ca" | sed 's/.*=/  /'
  case "$BIND" in 127.*) echo "Chỉ máy này vào được. Muốn dùng điện thoại: HTTPS_BIND=0.0.0.0 trong .env, rồi up lại." ;; *) echo "Điện thoại tải CA ở http://$(lan_ip):$REDIRECT/ca.crt" ;; esac
}

case ${1:-} in
  up)
    new=no; [ -n "$DOMAIN" ] || { make_cert && new=yes; }
    mkdir -p "$HTTPS_CERT_DIR"   # không có thì Docker tự tạo bằng quyền root
    dc up -d --build gateway core inventory queue blackbox
    [ $new = no ] || dc exec -T gateway nginx -s reload 2>/dev/null
    for _ in $(seq 60); do ready && break; dc logs gateway 2>&1 | grep -q "KHÔNG MỞ HTTPS" && break; sleep 1; done
    status ;;
  status) status ;;
  secrets)
    echo; echo "# scripts/https.sh secrets, $(date +%F). Cất kỹ TWO_FACTOR_KEY: mất nó thì mọi người phải cài lại đăng nhập hai lớp"
    [ "${TRUST_USER_HEADER:-}" = false ] || echo "TRUST_USER_HEADER=false"
    [ "${RATE_LIMIT_ENABLED:-}" = true ] || echo "RATE_LIMIT_ENABLED=true"
    for name in $SECRETS; do [ -n "${!name:-}" ] || echo "$name=$(openssl rand -hex 32)"; done
    if [ -z "${TICKET_PRIVATE_KEY:-}" ]; then pem=$(openssl genpkey -algorithm ed25519)
      echo "TICKET_PRIVATE_KEY=$(openssl pkey -outform DER <<<"$pem" | base64 -w0)"; echo "TICKET_PUBLIC_KEY=$(openssl pkey -pubout -outform DER <<<"$pem" | base64 -w0)"; fi ;;
  down) dc rm -sf blackbox >/dev/null 2>&1; docker compose --profile split up -d --no-deps gateway ;;
  *) sed -n '2,9s/^# \?//p' "$0"; exit 1 ;;
esac
