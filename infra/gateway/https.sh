#!/bin/sh
# Bật HTTPS cho gateway (ADR-0035). Chạy lúc container khởi động, chỉ khi dùng compose.https.yaml: viết thêm các đoạn mà nginx.conf đã chừa chỗ.
# Không bật được thì chỉ ghi log rồi thôi: cổng HTTP trong máy vẫn chạy.
set -eu
out=/etc/nginx/https tls=/etc/nginx/tls
rm -rf "$out"; mkdir -p "$out/main" "$out/http" "$out/server"
refuse() { echo "https: KHÔNG MỞ HTTPS: $*" >&2; exit 0; }

# Người khác tới được cổng này thì mọi giá trị dev trong repo là cửa mở sẵn: tự xưng là admin, tự ký token, tự báo đã trả tiền, tự in vé
case "$HTTPS_BIND" in
  127.*) ;;
  *)
    bad=""
    [ "$TRUST_USER_HEADER" = false ] || bad="$bad TRUST_USER_HEADER=false"
    [ "$RATE_LIMIT_ENABLED" = true ] || bad="$bad RATE_LIMIT_ENABLED=true"
    for name in $SECRETS_NEEDED; do case " $SECRETS_SET " in *" $name "*) ;; *) bad="$bad $name";; esac; done
    [ -z "$bad" ] || refuse "HTTPS_BIND=$HTTPS_BIND cho máy khác vào, nhưng .env còn thiếu:$bad. Chạy: scripts/https.sh secrets >> .env" ;;
esac
port=":$HTTPS_PORT"; [ "$HTTPS_PORT" != 443 ] || port=""

if [ -n "$HTTPS_DOMAIN" ]; then
  # Tên và email được ghép vào file cấu hình
  echo "$HTTPS_DOMAIN" | grep -qE '^[a-z0-9.-]+$' || refuse "HTTPS_DOMAIN không phải tên miền: $HTTPS_DOMAIN"
  echo "$HTTPS_EMAIL" | grep -qE '^[A-Za-z0-9._%+-]*@?[A-Za-z0-9.-]*$' || refuse "HTTPS_EMAIL không phải email"
  # Mỗi nơi cấp một thư mục: thử xong ở bản staging của Let's Encrypt rồi đổi sang bản thật thì không dùng lại chứng chỉ thử
  state=/var/cache/nginx/acme/$(echo "$ACME_DIRECTORY" | sed 's/[^A-Za-z0-9]/_/g')
  mkdir -p "$state"; chown nginx "$state"
  echo "load_module modules/ngx_http_acme_module.so;" > "$out/main/acme.conf"
  cat > "$out/http/acme.conf" <<EOF
acme_issuer ca {
    uri $ACME_DIRECTORY;
    ${HTTPS_EMAIL:+contact mailto:$HTTPS_EMAIL;}
    state_path $state;
    ssl_trusted_certificate $ACME_TRUST;
    accept_terms_of_service;
}
EOF
  certificate="acme_certificate ca $HTTPS_DOMAIN;
ssl_certificate \$acme_certificate;
ssl_certificate_key \$acme_certificate_key;
ssl_certificate_cache max=2;"
  target="https://$HTTPS_DOMAIN$port"
else
  [ -f "$tls/fullchain.pem" ] && [ -f "$tls/privkey.pem" ] || refuse "chưa có chứng chỉ, chạy scripts/https.sh up"
  certificate="ssl_certificate $tls/fullchain.pem;
ssl_certificate_key $tls/privkey.pem;"
  target="https://\$host$port"
fi

cat > "$out/server/tls.conf" <<EOF
listen 8443 ssl;
http2 on;
$certificate
ssl_protocols TLSv1.2 TLSv1.3;
ssl_session_cache shared:tls:10m;
ssl_session_timeout 1h;
EOF
# Chỉ gửi khi được bảo: trình duyệt nhớ nó, và với localhost thì mọi trang http://localhost khác của máy cũng hỏng theo
[ "$HTTPS_HSTS" = 0 ] || echo "add_header Strict-Transport-Security \"max-age=$HTTPS_HSTS\" always;" >> "$out/server/tls.conf"

# Cổng HTTP cho người ngoài: chỉ chuyển sang HTTPS. nginx tự trả lời câu đố ACME ở đây
cat > "$out/http/redirect.conf" <<EOF
server {
    listen 8088;
    # Điện thoại tải CA của máy này về để cài
    location = /ca.crt { types {} default_type application/x-x509-ca-cert; root $tls; }
    location / { return 308 $target\$request_uri; }
}
EOF
# Chứng chỉ mới thì nginx nạp lại cấu hình; người đang xem trực tiếp giữ kết nối hàng giờ, không để họ giữ worker cũ sống mãi
echo "worker_shutdown_timeout 1m;" > "$out/main/reload.conf"
echo "https: mở cổng HTTPS, địa chỉ ngoài là $target" >&2
