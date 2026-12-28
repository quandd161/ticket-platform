# 500.000 người trong phòng chờ cùng hỏi "tới lượt tôi chưa"

- Ngày đo: 2026-12-28, batch `raw/20261228-queue-crowd/`, `raw/20261228-queue-crowd-keepalive/`, `raw/20261228-split-gateway/`, `raw/20261228-regions-edge/` (máy: `machine.json`)
- Chạy lại: `LABEL=after scripts/bench-queue-crowd.sh` (~4,5 phút mỗi bản code)
- Quyết định liên quan: [ADR-0014](../adr/0014-waiting-room.md), mục 7 và 8. Bước **vào** hàng đã đo ở [báo cáo P4](2026-12-22-p4-waiting-room.md).

## Tóm tắt

- **Trước:** đúng giờ mở, người dùng chờ câu trả lời 7–9 giây (p50), 23–26 giây (p99). Sau đó hỏi tiến độ cũng chờ 7–14 giây.
- **Sau:** p50 dưới 0,1 giây ở cả hai giai đoạn; p99 0,2–1,6 giây lúc mở và dưới 0,5 giây về sau. Cùng số CPU.
- **Cái giá:** người đứng cuối hàng biết số thứ tự muộn hơn, tới 100 giây sau giờ mở (trước: 33 giây).
- **Phát hiện phụ:** nginx mở 8 worker trong container 1 CPU, nên gateway chỉ phục vụ được khoảng 1/3 khả năng.

## Cách đo

Gateway 1 CPU, `queue` 2 CPU (mặc định chỉ 0,25), Redis 1 CPU, cho vào 500 người/giây. 500.000 người được nạp sẵn vào Redis; k6 dùng 500 kết nối, mỗi kết nối đóng
vai 1.000 người và hỏi đúng lúc từng người phải hỏi. Đo từ 45 giây trước tới 120 giây sau giờ mở. "Chờ câu trả lời" tính từ lúc người đó phải hỏi, gồm cả lúc phải xếp
hàng để được gửi đi.

## Kết quả

| | Trước, lượt 1 | Trước, lượt 2 | Sau, lượt 1 | Sau, lượt 2 |
|---|---|---|---|---|
| 60 giây đầu sau giờ mở: chờ p50 / p99 (ms) | 9.475 / 23.121 | 7.152 / 25.635 | 7 / 189 | 20 / 1.649 |
| Sau đó: chờ p50 / p99 (ms) | 14.108 / 20.165 | 6.983 / 9.559 | 19 / 363 | 17 / 465 |
| Biết số thứ tự sau giờ mở p50 / muộn nhất (s) | 15 / 30 | 15 / 33 | 50 / 101 | 50 / 101 |
| Tới lượt mà chưa cầm được pass p50 / p99 / max (s) | (hỏng) | 5 / 24 / 31 | 1 / 3 / 4 | 1 / 3 / 5 |
| CPU `queue` lúc mở (trên 2) | 1,8 | 1,7 | 0,8–0,9 | 0,6–0,9 |
| CPU gateway về sau (trên 1) | 1,0 | 1,0 | 0,6–0,7 | 0,6–0,7 |

Không lượt nào có request lỗi. "Hỏng": ở lượt 1, script nạp người khi phòng của lượt chạy nóng còn mở, nên vài trăm người được cho vào sớm. Đã sửa trước lượt 2; các dòng khác không
bị ảnh hưởng đáng kể.

## Ba nguyên nhân

1. **Cả hàng hỏi lại trong 5 giây sau giờ mở.** Tức ~100.000 lượt/giây, trong khi `queue` 2 CPU chịu được ~17.000. Giờ app hẹn theo chỗ đứng: người thứ *r* hỏi lúc *r* / 5.000 giây
   sau giờ mở. Đo được đúng 5.400 lượt/giây, đều. Người đứng đầu hỏi trước, nên không ai tới lượt mà chưa biết.
2. **Gateway không cache tiến độ**, dù app đã cho phép giữ 1 giây. Giờ 200 lượt hỏi cùng lúc chỉ tạo một request vào app. `queue` chết thì gateway vẫn trả con số cuối.
3. **`worker_processes auto` đếm CPU của máy, không đếm giới hạn của container.** Chỉ bật cache thì gateway vẫn nghẽn ở ~13.000 lượt/giây. Đo riêng gateway: 8 worker 14.125
   request/giây, 1 worker 46.146.

**Sửa nguyên nhân 3 lại sinh lỗi mới.** `keepalive` tính theo từng worker, nên từ 8 xuống 1 worker thì chỉ còn giữ sẵn 256 kết nối cho 500 request cùng lúc. Gateway mở rồi
đóng liên tục và hết cổng: 3.699 lần `Address not available`, client nhận 503. Nâng lên 1.000 thì hết lỗi. Đo riêng gateway không thấy lỗi này, chỉ thấy khi chạy cả hệ thống.

## Lỗi số worker ở những chỗ khác

**Kết quả P5 có bị lệch không?** Ít. Chạy lại bản tách với v3, `inventory` 2 CPU, đổi qua lại gateway cũ và mới trên cùng một lượt dựng:

| | Vòng 1 | Vòng 2 | Vòng 3 |
|---|---|---|---|
| Gateway cũ (hold/giây) | 11.841 | 12.729 | 12.758 |
| Gateway mới (hold/giây) | 12.176 | 13.451 | 13.328 |
| CPU gateway, cũ → mới (giây) | 13,6 → 9,6 | 14,1 → 10,2 | 14,1 → 10,2 |

Nhanh hơn 3–6% và gateway tốn ít CPU hơn ~30%. Chỗ nghẽn vẫn là `inventory`, nên kết luận của P5 giữ nguyên. Chưa đo lại v2b và cấu hình `split` (inventory 1 CPU): hai chỗ đó chậm hơn,
gateway càng ít việc.

**`edge` của bản nhiều vùng** (ADR-0024) cũng có 8 worker trên 1 CPU, đã sửa. Đo riêng: 10.800–12.100 → 37.400–41.800 request/giây. Chạy lại cả stack hai vùng, gồm mất vùng và đứt mạng:
không khách nào mất tiền, invariant đúng. Hold và đơn mất 6 + 6 và 8 + 10, cùng loại với lần đo trước (1 + 3 và 1 + 9): COMMIT của hold và đơn không chờ vùng kia.

## Giới hạn

- 500 kết nối, không phải 500.000. Chưa tính chi phí giữ kết nối và TLS; ngoài đời phần này do CDN gánh.
- Script cho mọi người hỏi lượt đầu trong 30 giây (~17.000 lượt/giây) ở cả hai bản, nên **không đo được** lợi ích trước giờ mở. Theo công thức thì còn ~5.000 lượt/giây.
- Số người trong hàng không đổi lúc đo. Hàng còn dài ra nhanh ngay trước giờ mở thì người hỏi sớm được hẹn sớm hơn mức đúng, lúc đầu sẽ đông hơn 5.000/giây; chưa đo.
- `queue` mặc định 0,25 CPU: mức 1.500 lượt/giây trong `compose.yaml` là suy ra từ số đo ở 2 CPU, chưa đo riêng.
