# Monolith với hàng nghìn kết nối

- Ngày đo: 2026-12-30, batch `raw/20261230-monolith-crowd/` (máy: `machine.json`)
- Chạy lại: `scripts/bench-monolith-crowd.sh` (~12 phút cho 6 lượt), `RUNS="hold:10000 browse:10000"` cho mức làm app chết
- Cùng bài đo với [`inventory` và `core`](2026-12-30-many-connections.md), nhưng k6 gửi thẳng vào app vì monolith không có gateway đứng trước

## Tóm tắt

- **Ở 2.000 và 5.000 kết nối monolith không chết**, khác với `inventory` và `core`. Trước khi đo tôi đoán nó sẽ chết.
- **Ở 10.000 thì chết**, cũng vì JVM hết heap. `compose.yaml` không đặt tự khởi động lại cho `app`, nên nó nằm luôn.
- **Vấn đề đến sớm hơn: người mua phải xếp hàng cùng đám đông.** Với 2.000 người cùng giữ vé, một lượt mua trọn vẹn mất 12,6 giây (p50); ở 500 người là 3,8 giây.
- Giới hạn số kết nối của Tomcat không giải quyết được: app khoẻ, nhưng người mua không vào được.
- Đợt đo này chưa sửa gì. **Đã sửa ngay sau đó**, xem [báo cáo tiếp theo](2026-12-30-monolith-limit.md).

## Kết quả

App 2 CPU, RAM 1 GB (heap ~717 MB), chiến lược v2b, JVM đã nóng. Đám đông luôn có đủ số người chờ câu trả lời; cùng lúc đó 30 người mỗi giây mua trọn vẹn. Mỗi lượt 30 giây, hai số là hai lượt.

**Đám đông giữ vé**

| Người | Giữ được mỗi giây | Lượt lỗi mỗi giây | Mua xong | Một lượt mua p50 / p99 (giây) | App |
|---|---|---|---|---|---|
| 500 | 936 | 0 | 901/901 | 3,8 / 8,1 | sống |
| 2.000 | 917 | 47 | 753/753 | 12,6 / 29,6 | sống |
| 5.000 | 769 · 661 | 307 · 249 | 645/645 · 655/655 | 19,8 / 34,4 · 18,4 / 33,9 | sống, RAM 987–1.021 MB |
| 10.000 | 606 trong 5 giây đầu, rồi 0 | – | 0/587 | – | **chết vì hết heap** |

**Đám đông xem sự kiện**

| Người | Trang mỗi giây | Mua xong | Một lượt mua p50 / p99 (giây) | App |
|---|---|---|---|---|
| 500 | 12.524 | 901/901 | 0,2 / 1,1 | sống |
| 2.000 | 12.600 | 900/900 | 1,0 / 2,3 | sống |
| 5.000 | 5.677 · 4.577 | 901/901 · 901/901 | 2,8 / 7,0 · 3,5 / 12,2 | sống, RAM 1.007–1.026 MB |
| 10.000 | 4.362 trong 5 giây đầu, rồi 0 | 1/561 | – | **chết vì hết heap** |

Mẫu số nhỏ hơn 900 là vì người mua chờ quá lâu, k6 hết người để cho vào thêm. Vậy "mua xong hết" ở các dòng đó chỉ tính những người đã vào được.

- **Vì sao bền hơn bản tách:** heap 717 MB so với 320 MB, và 2 CPU trong một tiến trình. Khả năng cao đây là hơn về cỡ máy, không phải do kiến trúc; chưa đo hai bản với cùng heap.
- **Vì sao người mua chậm:** mọi việc dùng chung 20 kết nối Postgres. Hàng nghìn lượt giữ vé xếp hàng ở đó, và checkout, trả tiền đứng cùng hàng. Chờ quá 5 giây thì nhận 503.
- **5.000 đã sát giới hạn:** RAM chạm trần của container. Kiểm tra invariant (`/api/admin/invariants`) đạt ở mọi lượt app còn sống.
- Tomcat mặc định nhận tối đa 8.192 kết nối, nên ở mức 10.000 app chết với khoảng 8.000 request trong tay.

## Thử giới hạn kết nối của Tomcat

`SERVER_TOMCAT_MAX_CONNECTIONS=500`, đám đông giữ vé:

| Người | Giữ được mỗi giây | Mua xong |
|---|---|---|
| 2.000 | 964 | 114/641 |
| 5.000 | 939 | 62/618 |

App khoẻ và làm việc nhanh, nhưng 500 người đầu tiên giữ luôn kết nối của mình, còn người đến sau chờ tới lúc hết giờ. Đó là từ chối mà không báo, và không phân biệt được ai đang trả tiền. Trong bài đo không ai rời đi nên đây là trường hợp xấu nhất,
nhưng trình duyệt thật cũng giữ kết nối mở.

## Nếu muốn sửa

Làm trong app việc mà gateway làm cho bản tách: đếm số request đang xử lý theo hai nhóm (đám đông, và người đã giữ được vé), quá giới hạn thì trả 503 ngay trước khi tốn heap và kết nối database. Người xem trực tiếp (SSE) phải đếm riêng.
Thêm `restart: unless-stopped` cho `app` thì ít nhất nó tự sống lại.

## Còn hở

- Chưa đo mức giữa 5.000 và 10.000, nên chưa biết đúng điểm gãy.
- Chỉ đo v2b. Mức 5.000 có hai lượt, các mức khác một lượt. k6 cùng máy với app.
