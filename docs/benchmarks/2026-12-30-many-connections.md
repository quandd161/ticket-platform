# `inventory` và `core` với hàng nghìn kết nối

- Ngày đo: 2026-12-30, batch `raw/20261230-many-connections/` (máy: `machine.json`)
- Chạy lại: `PART=crowd REPLICAS=1 STRATEGY=V2B_COMMIT_TOGETHER CROWDS="500 2000 5000" scripts/bench-inventory-instances.sh` (~6 phút), thêm `SERVICE=core` cho `core`
- Quyết định liên quan: [ADR-0016](../adr/0016-split-services.md) mục 11

## Tóm tắt

- **2.000 người cùng bấm là đủ giết service.** JVM hết heap và thoát, mất cả service trong lúc nó khởi động lại. `inventory` chết thì không ai giữ được vé; `core` chết chỉ vì có người *xem* sự kiện, và người đang trả tiền bị chặn theo.
- **Đã sửa ở gateway, code Java không đổi:** giới hạn số request cùng lúc của mỗi instance, và tách cửa của người đã giữ được vé khỏi cửa của đám đông.
- Sau khi sửa, với 5.000 kết nối: không service nào chết, và **mọi người mua đều mua xong** (trước: 0/600 và 181/599).
- Mất một instance `core` đúng lúc hệ thống chạy hết CPU thì vẫn có vài chục tới vài trăm lượt phải gửi lại. Chưa biết giới hạn mới làm việc này tốt lên hay kém đi (mục 3).

## Cách đo

`k6/crowd.js`: mỗi người một kết nối riêng, xong là có người khác thế chỗ, nên luôn có chừng đó người chờ câu trả lời. Bị từ chối thì gửi lại sau khoảng 2 giây với cùng Idempotency-Key.
Bài `inventory`: đám đông giữ vé. Bài `core`: đám đông xem danh sách sự kiện và giá. Cùng lúc đó 30 người mỗi giây mua trọn vẹn: giữ vé, checkout, trả tiền. Mỗi lượt 30 giây, một instance 1 CPU, RAM 640 MB (heap 320 MB), JVM đã nóng, chiến lược v2b.

## 1. Trước khi sửa

| Kết nối | `inventory`: mua xong | Restart | `core`: mua xong | Restart |
|---|---|---|---|---|
| 500 | 901/901 | 0 | 900/900 | 0 |
| 2.000 | 316/746, đo lại 462/627 | 1 | 94/629, đo lại 48/618 | 1 |
| 5.000 | 181/599 | 1 | 0/600 | 1 |

- Log của cả hai service: `Terminating due to java.lang.OutOfMemoryError: Java heap space`. Với virtual thread, không có gì ở app giới hạn số request đang xử lý; mỗi request chiếm một ít heap trong lúc chờ kết nối database.
- Service bật lại thì cả đám đông vẫn đang đợi, và nó phải khởi động với JVM nguội.
- Ở 5.000, k6 cũng không khởi tạo đủ người mua, nên mẫu số nhỏ hơn 900. Mẫu số ở mức 2.000 cũng vậy.
- `queue` từng chết đúng kiểu này và đã được giới hạn từ trước; hai service kia thì chưa ai thử.

## 2. Hai cửa, mỗi cửa một giới hạn

| Service | Cửa đám đông | Cửa riêng |
|---|---|---|
| `inventory` | 200: giữ vé, xem số vé còn | 100: xem hoặc trả hold của mình, lời gọi nội bộ (checkout) |
| `core` | 200: sự kiện, giá, sơ đồ ghế, đăng nhập và mọi thứ còn lại | 300: checkout, trả tiền, đơn, vé, soát vé, admin, lời gọi nội bộ |

Quá giới hạn thì gateway trả 503 ngay. Tổng không quá 500 cho mỗi instance, mức mà cấu hình cũ đã chịu được. Người xem số vé trực tiếp (SSE) đi đường riêng như cũ và **chưa có giới hạn**.

Kết quả với từng mức giới hạn của cửa đám đông (cửa riêng là 100):

| | `inventory`: giữ được mỗi giây | checkout p99 (giây) | `core`: trang mỗi giây | checkout p99 (giây) |
|---|---|---|---|---|
| 500 kết nối, không giới hạn (hai lượt) | 682 · 817 | 4,9 · 4,5 | 3.206 · 2.585 | 1,6 · 1,7 |
| 500 kết nối, 100 / 200 / 400 | 814 / 921 / 926 | 0,5 / 0,9 / 1,6 | 2.214 / 1.911 / 2.685 | 0,7 / 1,3 / 1,7 |
| 5.000 kết nối, 100 / 200 / 400 | 961 / 963 / 1.078 | 0,5 / 2,1 / 5,2 | 1.362 / 2.794 / 3.748 | 1,2 / 1,2 / 1,6 |

Ở mọi ô, tất cả người mua đều mua xong. Số trang mỗi giây của `core` nhảy nhiều giữa các lượt, nên đừng đọc nó như xếp hạng. Giới hạn cao thì ít từ chối hơn khi chỉ đông vừa phải; giới hạn thấp thì checkout nhanh hơn.

**Cái giá:** ở mức 500 kết nối, trước đây gần như không ai bị từ chối; giờ mỗi giây khoảng 150 lượt giữ vé bị bảo quay lại, và người xui phải thử tới 6,6 giây (p99) thay vì chờ 2,6–3,1 giây.

Chạy lại bằng đúng cấu hình cuối trong repo:

| | `inventory`: mua xong | checkout p99 | `core`: mua xong | checkout p99 |
|---|---|---|---|---|
| 2.000 kết nối | 901/901 | 0,9 giây | 900/900 | 1,2 giây |
| 5.000 kết nối | 901/901 | 1,0 giây | 901/901 | 1,0 giây |

Không service nào khởi động lại. Riêng người mua ở bài `inventory` vẫn phải tranh chỗ với đám đông ở bước giữ vé: p50 2–4 giây, p99 16–22 giây.

## 3. Mất từng instance

Ba instance, dừng / giết / treo lần lượt từng instance (như [báo cáo 29/12](2026-12-29-core-instances.md)):

- **`inventory`** (v3, 1.500 lượt giữ vé mỗi giây): 5 lỗi, bản cũ 8. Lúc một instance bị treo, giữ vé p99 dưới 0,1 giây; bản cũ tới 5 giây. Một lượt mỗi bản.
- **`core`** (80 người mua mỗi giây), tổng số lượt lỗi của từng lần đo:

| Cửa riêng / cửa đám đông | Lần 1 | Lần 2 | Lần 3 |
|---|---|---|---|
| Không giới hạn (cũ) | 32 | 5 | 199 |
| 100 / 400 | 266 | 518 | 55 |
| **300 / 200 (đã chọn)** | 74 | 350 | – |

Không lần nào có người bỏ cuộc, tiền ↔ đơn ↔ vé khớp ở cả tám lần. Lỗi dồn vào 15 giây một instance bị treo: hai instance còn lại chạy hết CPU, nên hệ thống khi thì theo kịp, khi thì không.
**Nhiễu lớn hơn khác biệt, nên không kết luận được bản mới tốt hay kém hơn bản cũ ở chỗ này**; khả năng kém hơn một chút là có. Mức 300 cho cửa riêng được chọn vì người đang trả tiền đáng được ưu tiên, không phải vì số đo chứng minh nó tốt hơn.

## Còn hở

- **Monolith không có gateway đứng trước.** Đã thử sau đó: nó chịu được 5.000 kết nối nhưng chết ở 10.000 ([báo cáo](2026-12-30-monolith-crowd.md)). Giờ app tự giới hạn ([báo cáo](2026-12-30-monolith-limit.md)).
- Gateway không giới hạn SSE. App chỉ nhận 5.000 người xem mỗi instance (`max-viewers`), nhưng mức đó chưa đo với heap 320 MB của `inventory`.
- Cửa vào của bản nhiều vùng (`edge.conf.template`) lúc đó chưa có giới hạn tương tự; đã thêm sau ([báo cáo](2026-12-31-region-crowd.md)).
- Bài đo chỉ có hai loại đám đông. Đăng nhập (tốn CPU để băm mật khẩu) và sơ đồ ghế (câu trả lời lớn) chưa đo.
- `PART=scale` của `bench-inventory-instances.sh` cho 400 người giữ vé cùng lúc, nên với một instance giờ sẽ có lượt bị từ chối và không so được với số cũ. `bench-split.sh` dùng 200, vừa đúng giới hạn; chưa chạy lại.
- Phần lớn các ô chỉ có một lượt đo 30 giây, k6 cùng máy với hệ thống. Lượt `inventory` mức 400 với 5.000 kết nối trùng lúc ổ đĩa chậm (`slowPct` 24%).
