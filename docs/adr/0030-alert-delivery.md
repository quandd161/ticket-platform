# ADR-0030: Cảnh báo phải tới nơi, kể cả khi người canh chết

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0016](0016-split-services.md), [ADR-0021](0021-failure-handling.md), [ADR-0027](0027-redis-memory-limit.md)

## Bối cảnh

Prometheus gửi cảnh báo qua Alertmanager tới email. Còn ba chỗ im lặng: ở bản tách, một service chết mà service khác còn sống; Postgres hoặc Redpanda chết (app vẫn trả lời
Prometheus như thường); và chính Prometheus hoặc Alertmanager chết.

## Quyết định

### Service chết

1. **"Đã chết" nghĩa là 12 giờ qua từng có, giờ không còn.** Container dừng thì DNS của Docker mất tên, nên số liệu của nó biến mất chứ không về 0: luật kiểu `up == 0` không bao giờ kêu.
   Nhờ vậy cũng không phải khai báo máy nào chạy service nào; máy chỉ chạy hạ tầng thì không bị báo.
2. **Mỗi service một thư, nói rõ khách không làm được gì.** Cả bản tách chết thì chỉ có một thư `AppDown`. Dashboard chết, hoặc mất một trong nhiều instance, là mức nhẹ hơn.
3. Gateway có cổng 8084 chỉ để trả lời Prometheus. Postgres và Redpanda được hỏi thẳng.

### Người canh chết

4. **Container `watchdog` gửi thư thẳng qua SMTP**, không qua Alertmanager. Nó hỏi `/-/healthy` của cả hai bên mỗi 5 giây, im 30 giây thì báo.
5. **Một cảnh báo luôn kêu (`Watchdog`) làm nhịp tim**, đi hết đường Prometheus → Alertmanager → `watchdog`. Mất nhịp 3 phút thì báo, kể cả khi hai bên vẫn trả lời: luật không nạp được, mạng giữa
   hai bên đứt, hay ai đó chặn mọi cảnh báo.
6. **Nhịp tim mang giờ Prometheus tính ra nó.** Prometheus chết rồi thì Alertmanager còn gửi lại bản cũ thêm khoảng bốn phút, nên giờ nhận được không nói lên điều gì.
7. **Prometheus canh lại `watchdog`** (`WatchdogDown`). Phải hai thứ cùng chết mới im lặng.
8. **Cả máy chết thì phải nhờ bên ngoài.** Đặt `HEARTBEAT_URL` thì `watchdog` gọi địa chỉ đó mỗi phút khi mọi thứ ổn, và ngừng gọi khi có chuyện. Không đặt thì không gọi ra ngoài.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Hai Prometheus và hai Alertmanager | Đúng cho chạy thật nhiều máy. Trên một máy thì chúng chết cùng nhau, mà vẫn cần người ngoài canh |
| Chỉ dùng dịch vụ canh nhịp tim bên ngoài | Bắt phải có tài khoản mới biết Prometheus chết, và thư không nói được cái gì chết |
| Liệt kê service phải có trong cấu hình | Rõ hơn, nhưng mỗi cách chạy (monolith, tách, chỉ hạ tầng) một danh sách, quên sửa là báo nhầm hoặc im lặng |
| Cho Prometheus coi Docker là nguồn target | Thấy được container đã dừng, nhưng phải đưa Docker socket (tức quyền root của máy) cho nó |

## Hệ quả

- **Chủ động tắt một service cũng bị báo**, nhắc lại mỗi 30 phút trong 12 giờ. Chặn trước: `docker compose exec alertmanager amtool --alertmanager.url=http://localhost:9093 silence add service=core -d 2h -c "bảo trì" -a <tên>`.
- Chết quá 12 giờ thì cảnh báo tự tắt và có thư "đã hết" dù service chưa sống lại; nội dung thư nói rõ điều này.
- Tạo lại container Prometheus thì mất lịch sử (nó không có volume): service đang chết lúc đó không được báo tiếp.
- **Hòm thư hỏng thì cả hai đường cùng im** (sai mật khẩu SMTP, nhà cung cấp chết): Alertmanager và `watchdog` dùng chung `SMTP_*`. Chỉ thấy ở log của Alertmanager.
- `HEARTBEAT_URL` vẫn được gọi khi app chết, vì chuyện đó đã có thư. Nó chỉ trả lời câu "hệ thống cảnh báo còn sống không".

## Kiểm chứng

- `infra/prometheus/alerts.test.yml`: từng luật, gồm cả target biến mất, đổi từ bản tách sang monolith, máy chỉ chạy hạ tầng.
- `infra/watchdog/watchdog_test.py`: khởi động lại nhanh không phải là chết, mất nhịp, gửi thư hỏng thì thử lại, máy vừa ngủ dậy.
- `scripts/check-alerts.sh` giết từng thứ trong bản tách thật. Một lượt, giây từ lúc giết tới lúc thư nằm trong hộp:

| Giết | Thư tới sau |
|---|---:|
| Postgres | 21 |
| gateway | 26 |
| inventory | 31 |
| Redpanda | 36 |
| `watchdog` | 70 |
| Prometheus | 36 |
| Alertmanager | 40 |
| Cả bản tách | 28 (một thư) |
| Nhịp tim bị chặn, hai bên vẫn sống | 175 |
