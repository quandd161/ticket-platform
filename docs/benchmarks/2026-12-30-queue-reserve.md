# Giữ chỗ cho người đã tới lượt lấy pass

- Ngày đo: 2026-12-30, batch `raw/20261230-queue-reserve/` (máy: `machine.json`), tiếp theo [báo cáo quá tải](2026-12-30-queue-overload.md)
- Chạy lại: `USERS=300000 VUS=3000 QUEUE_CPUS=0.25 QUEUE_JVM_CPUS=1 QUEUE_ASKS_PER_SECOND=750 ARRIVE="-20:0" SECONDS_=30 scripts/bench-queue-crowd.sh` (~4 phút, thêm `REPLICAS=2` cho 2 instance)
- Quyết định liên quan: [ADR-0014](../adr/0014-waiting-room.md) mục 7 và 10

## Tóm tắt

- Lúc quá tải, số người cầm được pass trong 30 giây đầu sau giờ mở tăng từ 7.159 lên **12.843–14.393** với 1 instance (mặc định), và từ 10.283–10.907 lên **~14.400** với 2 instance. Có khoảng 16.000 người tới lượt.
- Phải đổi **hai thứ cùng lúc**: chia chỗ ở gateway, và hẹn người trong hàng hỏi lại thưa hơn. Đổi một thứ thì được rất ít.
- **Đoán ban đầu sai một nửa.** Báo cáo trước đoán người lấy pass bị người *xin vào hàng* chen. Thật ra họ bị chen nhiều nhất bởi người *đã ở trong hàng* đang hỏi số thứ tự.
- Cái giá: người cuối hàng biết số thứ tự muộn gấp đôi, và mất một instance thì có người xin vào hàng bị bảo quay lại sau 2 giây.

## Hai lỗi của bài đo cũ

1. **k6 làm số xấu hơn thực tế.** Mỗi kết nối đóng vai 100 người và hỏi lần lượt, nên người đã tới lượt phải chờ 5–6 giây sau lượt hỏi của người khác. Giờ người đã ở trong hàng được hỏi trước.
   Chỉ riêng việc này, cộng với JVM nóng hơn, đã đưa cùng một cấu hình (2 instance) từ 4.227 lên ~10.000 người cầm pass. Vậy con số "70% số lượt chưa có người dùng" ở báo cáo trước là quá xấu; đo đúng thì khoảng 37%.
2. **Script hẹn 5.000 lượt hỏi mỗi giây**, mức dành cho 2 CPU, trong khi cấu hình thật ở `compose.yaml` là 1.500.

## Kết quả

300.000 người vào hàng trong 20 giây cuối trước giờ mở, 3.000 kết nối, 0,25 CPU mỗi instance. Số trong bảng là số người cầm được pass trong 30 giây đầu; nhiều số là nhiều lượt đo; lượt cuối của ô 1 instance (14.393) chạy bằng đúng cấu hình trong repo.
"Chỗ" là số request cùng lúc mỗi instance nhận: người xin vào hàng / người đã ở trong hàng.

| Instance | Hẹn hỏi lại (lượt/giây) | Chung 300 (cũ) | 200 / 100 | 200 / 200 | **100 / 200** | 100 / 300 |
|---|---|---|---|---|---|---|
| 2 | 5.000 | 10.025 · 10.076 | 7.902 | – | 11.460 | 9.177 · 10.177 |
| 2 | 1.500 | 10.907 · 10.283 | 7.820 | – | 11.454 · 12.224 | – |
| 2 | **750** | 10.873 · 10.416 | – | 14.389 | **14.386 · 14.410** | – |
| 1 | 1.500 | 7.159 | – | – | – | – |
| 1 | **750** | 6.210 | – | 10.569 | **14.365 · 12.843 · 14.393** | – |

Người cầm được pass thì lấy nhanh hơn. Với 1 instance, p50 từ lúc tới lượt tới lúc cầm pass giảm từ 6,8 giây còn 2,6–3,2 giây. Số người vào được hàng không giảm rõ rệt (1 instance: 75.809 trước, 70.708 và 89.568 sau).

**Vì sao phải đổi cả hai:** để lấy pass cần hai lượt hỏi, một để biết số thứ tự và một để lấy pass. Sau giờ mở, app hẹn mọi người trong hàng hỏi số thứ tự, người đứng đầu hỏi trước.
Hẹn quá sức thì phần lớn bị từ chối, ai cũng thử lại sau 2 giây và người đứng đầu lẫn vào đám đông: có chỗ riêng cũng không giúp được vì họ tranh nhau trong chính chỗ đó. Hẹn thưa mà không có chỗ riêng thì người xin vào hàng lấp hết phần vừa trống.

## Cái giá

- **Biết số thứ tự muộn hơn.** 300.000 người thì người cuối hàng biết số sau 400 giây, trước là 200; 500.000 người thì ~11 phút, trước là ~5,5. Không ai tới lượt mà chưa được hẹn hỏi, vì hẹn 750 vẫn nhanh hơn cho vào 500 người mỗi giây.
- **Mất một instance thì có người bị bảo quay lại.** 3 instance × 1 CPU, 500.000 người, dừng / giết / treo từng instance:

| Chỗ | Lượt bị từ chối (trên ~2 triệu) | Trong đó của người đã ở trong hàng | Cầm pass trong 75 giây |
|---|---|---|---|
| Chung 300 (cũ) | 0 | 0 | 36.752 |
| 200 / 200 | 571 | 84 | 36.780 |
| **100 / 200** | 50.250 · 69.725 | 222 · 31 | 36.931 · 36.861 |

  Lượt thứ hai của 100 / 200 đo cùng ngày, sau khi sửa log của gateway (`raw/20261230-gateway-log/`). Hơn 99% xảy ra trước giờ mở, lúc vào trước hay sau không đổi chỗ đứng (thứ tự xếp ngẫu nhiên), và cả 500.000 người đều vào được hàng. Chọn 100 / 200 vì với 1 instance nó hơn 200 / 200 rõ rệt.
  Chạy `queue` với nhiều CPU thì nên nâng mức 100 này lên.

## Còn hở

- **Hạn của pass tính từ lúc tới lượt**, không phải từ lúc lấy. Lấy muộn vài giây là mất vài giây trong 5 phút mua vé; quá 5 phút thì mất lượt. Báo cáo trước viết "không mất lượt" là sai, đã sửa.
- Vẫn còn 10–20% số lượt chưa cầm được pass trong 30 giây đầu, p99 là 14–18 giây.
- Mỗi ô có một tới ba lượt, k6 cùng máy với hệ thống. Các lượt trong một hàng của bảng chạy nối tiếp trên cùng container, chỉ nạp lại cấu hình nginx, nên lượt sau có JVM nóng hơn một chút.
- Trong 5 giây đầu của lượt 200 / 100 (hẹn 5.000), `queue` gần như không nhận được request nào. Khả năng cao là instance bị nghỉ 5 giây ngay sau khi nạp lại cấu hình; không kiểm tra lại, và lượt đó không ảnh hưởng tới lựa chọn.
- Mức 750 chỉ đúng cho 0,25 CPU mỗi instance và 500 người vào mỗi giây. Cho vào nhanh hơn 750 thì app tự dùng tốc độ cho vào.
