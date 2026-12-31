# ADR-0035: HTTPS ở gateway

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0016](0016-split-services.md), [ADR-0030](0030-alert-delivery.md), [ADR-0034](0034-gate-page.md)

## Bối cảnh

Trang soát vé cần camera, và trình duyệt chỉ cho dùng camera khi trang mở bằng HTTPS. Mật khẩu và token cũng không nên đi qua mạng dưới dạng chữ thường.

## Quyết định

1. **HTTPS kết thúc ở gateway**, các service phía sau vẫn nói HTTP trong mạng Docker. App không phải đổi gì.
2. **Nằm trong một file compose riêng**, bật bằng `scripts/https.sh up`. Các bài đo vẫn đi HTTP như cũ nên còn so được với số cũ, và hai stack trên một máy không tranh cổng.
3. **Hai nguồn chứng chỉ:**
   - Không có tên miền: script tạo một CA cho riêng máy này và ký chứng chỉ cho `localhost`, `<tên máy>.local` và địa chỉ mạng của máy. Đổi mạng hoặc sắp hết hạn thì `up` ký lại bằng CA cũ, điện thoại không phải cài lại.
   - Có `HTTPS_DOMAIN`: nginx tự xin và tự gia hạn ở Let's Encrypt, bằng module ACME có sẵn trong image đang dùng.
4. **CA của máy chỉ ký được cho mạng riêng và tên `.local`** (name constraints). Lộ khoá CA cũng không giả được trang ngân hàng trên điện thoại đã cài nó. Khoá này không được đưa vào container.
5. **Mặc định chỉ máy này vào được. Mở cho máy khác mà còn giá trị dev thì cổng không mở**: những giá trị đó nằm trong repo, ai đọc cũng tự thành admin hoặc tự báo đã trả tiền được. Gateway chỉ biết khoá nào đã đặt, không
   biết giá trị.
6. **Cổng HTTP cho người ngoài chỉ chuyển hướng** (308) và đưa CA cho điện thoại. HSTS tắt mặc định, vì với `localhost` nó làm hỏng mọi trang `http://localhost` khác của máy.
7. **Hai cảnh báo**: chứng chỉ còn dưới 10 ngày, và gateway sống mà HTTPS không bắt tay được. Cần thêm `blackbox-exporter`, vì nginx không báo hạn chứng chỉ.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Chứng chỉ tự ký, bấm bỏ qua cảnh báo | Service worker không chạy, nên mất mạng là không mở được trang soát vé |
| `mkcert` | Tiện, nhưng thêm một thứ phải cài ở mỗi máy, và CA của nó ký được cho mọi tên miền |
| Certbot cạnh nginx | Thêm container, volume chung và việc báo nginx nạp lại; module ACME lo cả ba |
| Caddy hoặc Traefik đứng trước gateway | Thêm một chặng và một file cấu hình nữa cho cùng một việc |
| HTTPS trong từng app Spring | Mỗi service phải giữ khoá, và monolith là thứ duy nhất được lợi |

## Hệ quả

- **Monolith và bản nhiều vùng chưa có HTTPS.**
- Mỗi kết nối HTTPS tốn khoảng 28 KB RAM ở gateway, HTTP khoảng 5 KB (4.000 kết nối: 115 MB và 18 MB). Giới hạn RAM của gateway khi có HTTPS là 512 MB.
- CPU cho bắt tay TLS lúc hàng nghìn người cùng vào chưa đo; gateway chỉ có 1 CPU.
- Mỗi máy dev có CA riêng, nên điện thoại phải cài CA của từng máy.
- `scripts/https.sh secrets` đổi khoá ký vé: vé đã phát bằng khoá dev thành vé giả.

## Kiểm chứng

- `GatewayHttpsTests`, với đúng các file chạy thật: Java kiểm tra tên và giới hạn của CA; HTTP/2; đường nội bộ vẫn đóng; cổng không mở khi thiếu bất kỳ loại khoá nào; xin và gia hạn chứng chỉ với Pebble, bản thử của Let's Encrypt.
- Cả stack qua HTTPS bằng Chrome: đăng nhập, soát vé, service worker, danh sách ghế trực tiếp. Thay chứng chỉ lúc đang có request: 500/500 lượt thành công.
- `alerts.test.yml` cho hai cảnh báo.
- **Chưa thử** với Let's Encrypt thật (cần tên miền) và chưa cài CA lên điện thoại thật.
