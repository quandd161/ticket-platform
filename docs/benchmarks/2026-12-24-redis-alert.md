# Cảnh báo Redis sắp đầy đến sớm bao nhiêu

- Ngày đo: 2026-12-24, batch `raw/20261224-redis-alert/` (máy: `machine.json`)
- Chạy lại: `scripts/bench-redis-alert.sh` (~3,5 phút)
- Quyết định liên quan: [ADR-0027](../adr/0027-redis-memory-limit.md)

## Tóm tắt

- **Cảnh báo theo đà tăng đến trước lúc đầy 73 giây**, ở tốc độ bán nhanh nhất của v3. Ngưỡng 80% chỉ đến trước 18 giây.
- **Làm theo hướng dẫn trong cảnh báo thì cứu được:** nới RAM lúc đang bán, không khởi động lại, không hold nào bị từ chối.
- **Cái giá:** đợt bán dồn dập dừng ở 60% thì cảnh báo vẫn kêu thêm 45 giây rồi tự tắt.
- **Cảnh báo mới chỉ hiện trên Prometheus và Grafana.** Chưa gửi tới điện thoại hay chat của ai.

## Cách đo

Redis, exporter và Prometheus đúng như `compose.yaml`, ở mức RAM mặc định (1.536 MB, `maxmemory` 768 MB). Nạp hold giống v3 với 9.400 hold/giây, mức cao nhất từng đo ở
[P5](2026-12-23-p5-split.md). Mỗi kịch bản chạy một lần, ba kịch bản chạy song song.

## Kết quả

| Kịch bản | Báo theo đà tăng | Báo 80% | Báo đầy | Bị từ chối lần đầu |
|---|---|---|---|---|
| Nạp tới đầy | giây 87,7 | giây 142,4 | giây 162,5 | giây 160,4 |
| Nới RAM gấp đôi 20 giây sau cảnh báo đầu | giây 87,7 | không cần | không cần | **không có** (1,68 triệu hold, mức cũ chỉ chứa 1,51 triệu) |
| Nạp tới 60% rồi ngừng ở giây 96,8 | giây 87,6 → tắt ở 142,3 | | | |

Ngoài kịch bản trên: giết Redis thì `RedisUnreachable` báo sau 23 giây; tắt exporter cũng báo.

## Vì sao có hai mức

Redis đi từ rỗng tới đầy trong 160 giây. Ở tốc độ đó, 20% cuối chỉ là khoảng 30 giây, trừ đi thời gian thu số liệu (5 giây một lần) thì không đủ để ai làm gì. Luật theo đà tăng hỏi "cứ thế này
thì 10 phút nữa có đầy không", và chỉ xét khi đã dùng quá nửa, để lúc vừa mở bán không kêu vô ích.

Bán chậm hơn thì được báo sớm hơn, tối đa khoảng 10 phút. Trường hợp này mới kiểm tra bằng dữ liệu giả lập (`infra/prometheus/alerts.test.yml`), chưa chạy thật.
