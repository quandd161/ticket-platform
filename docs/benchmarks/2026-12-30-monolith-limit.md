# Monolith tự từ chối bớt khi quá đông

- Ngày đo: 2026-12-30, batch `raw/20261230-monolith-limit/` (máy: `machine.json`)
- Chạy lại: `scripts/bench-monolith-crowd.sh`; thêm `:CROWD_LIMIT=0,MEMBERS_LIMIT=0` vào một lượt để bỏ giới hạn
- Tiếp theo [bài đo monolith với hàng nghìn kết nối](2026-12-30-monolith-crowd.md). Quyết định: [ADR-0016](../adr/0016-split-services.md) mục 12

## Tóm tắt

- App đếm số request đang xử lý theo hai nhóm: **đám đông 200**, **người đã giữ được vé 300**. Quá thì trả 503 ngay.
- **10.000 kết nối không còn làm app chết**: năm lượt ở mức đó trên cùng một app, sống cả năm. Trước đó nó chết ở cả hai loại đám đông.
- **Người mua nhanh hơn**: với 2.000 người cùng giữ vé, một lượt mua mất 3,0 giây (p50) thay vì 12,1; với 5.000 người là 3,6 thay vì 22,5.
- Phải hạ heap từ 70% xuống 60% RAM. Để 70% thì app hết RAM của container và bị giết ở một trong hai lượt 10.000 người xem.
- Đổi lại: đông vừa phải (500 kết nối) đã có người bị bảo quay lại, và lượt giữ vé đầu tiên vẫn là may rủi: 1% người mua mất hơn 18 giây.

## Trước và sau

App 2 CPU, RAM 1 GB, v2b, JVM đã nóng. Đám đông luôn có đủ số người chờ câu trả lời, bị từ chối thì ~2 giây sau gửi lại; cùng lúc đó 30 người mỗi giây mua trọn vẹn. Mỗi lượt 30 giây.
"Trước" là cùng bản code, tắt giới hạn, heap 70%. "Sau" là cấu hình mặc định mới, heap 60%, 11 lượt liên tiếp trên cùng một app.

| Đám đông | | Việc xong mỗi giây | Mua xong | Một lượt mua p50 / p99 (giây) | RAM cao nhất |
|---|---|---|---|---|---|
| 2.000 giữ vé | trước | 951 | 771/771 | 12,1 / 29,6 | 1.024 MB |
| | **sau** | 983 | 901/901 | **3,0** / 18,6 | 904 MB |
| 5.000 giữ vé | trước | 805 | 618/618 | 22,5 / 34,6 | 1.033 MB |
| | **sau** | 1.350 | 901/901 | **3,6** / 25,2 | 904 MB |
| 5.000 xem | trước | 4.763 | 900/900 | 3,4 / 8,5 | 1.033 MB |
| | **sau** | 9.152 | 901/901 | **0,6** / 6,5 | 928 MB |
| 10.000 giữ vé (hai lượt) | **sau** | 1.218 · 1.302 | 901/901 · 900/900 | 4,6 / 28,7 · 3,6 / 23,8 | 928–942 MB |
| 10.000 xem (ba lượt) | **sau** | 7.321 · 7.590 · 8.584 | 884/888 · 901/901 · 901/901 | 1,8 / 9,3 · 2,4 / 9,7 · 1,8 / 8,2 | 933–943 MB |

Mức 10.000 khi chưa có giới hạn lấy ở batch trước cùng ngày: chết cả hai lượt, mua xong 0/587 và 1/561. Ở bản "trước", mẫu số nhỏ hơn 900 vì người mua chờ lâu tới mức k6 hết người để cho vào thêm.

- **Đã giữ được vé thì đi nhanh**: checkout và trả tiền mỗi bước 0,1–0,3 giây (p50), dưới 2 giây (p99) ở mọi mức; trước đó p99 tới 29 giây.
- **Chỗ chậm còn lại là lượt giữ vé đầu tiên.** Người mua lúc đó vẫn là đám đông và phải thử lại tới khi trúng chỗ. Muốn chờ có thứ tự thì dùng phòng chờ.
- **Vì sao tổng số việc cũng tăng**: 20 kết nối Postgres là trần, cho thêm request vào chỉ làm hàng chờ dài ra. Chờ quá 5 giây thì hỏng, và công đã bỏ ra là phí.
- Kiểm tra invariant (`/api/admin/invariants`) đạt ở mọi lượt.
- Bốn người mua ở một lượt 10.000 bị lỗi kết nối và chưa mua xong khi hết giờ. Có lẽ vì Tomcat chỉ nhận 8.192 kết nối; chưa kiểm tra.

## Bị giết dù heap không cạn

Lần đo đầu giữ heap 70% (các file `limit-*`). Bảy lượt đầu tốt, lượt thứ tám (10.000 người xem) app biến mất rồi tự bật lại, nên một nửa số lượt mua mất hơn 25 giây. Log app không có gì; log kernel ghi container hết 1 GB, tiến trình java lúc đó 969 MB.
(Trong file kết quả của lượt này, CPU của app là số âm vì bộ đếm về 0 khi container bật lại.)

- Heap 717 MB và phần ngoài heap khoảng 250 MB là đã gần đầy.
- 10.000 kết nối làm kernel giữ thêm tới ~50 MB, và phần này tính vào RAM của container.
- Đo riêng lượt đó trên app mới bật thì sống, ở mức 992 MB. App chạy lâu mới lộ ra, nên các lượt "sau" ở trên dồn vào một app.

Heap 60% (614 MB) là đủ vì app giờ chỉ giữ 500 request cùng lúc, cộng các kết nối đang mở.

**v3 cũng cần mức này.** v3 giữ được nhiều vé hơn hẳn nên tốn RAM hơn. Đám đông giữ vé, đã có giới hạn:

| Heap | Người | Giữ được mỗi giây | Mua xong | RAM cao nhất |
|---|---|---|---|---|
| 60% | 500 | 5.870 | 901/901 | 969 MB |
| 60% | 2.000 | 6.884 | 901/901 | 976 MB |
| 60% | 200 | 8.552 | 901/901 | 976 MB |
| 70% | 500 | 6.514 | 900/900 | 1.024 MB |
| 70% | 2.000 | ~7.600 trong 20 giây đầu | 867/867 | **bị giết vì hết RAM**, tự bật lại |
| 70% | 200 | 6.228 | 901/901 | 868 MB (app vừa dựng lại) |

Mỗi mức một lượt, nên 5.870 so với 6.514 chưa nói được là heap nhỏ làm v3 chậm đi. Với 976 trên 1.024 MB, v3 vẫn không còn dư nhiều.

## Cách làm

- `shared/InFlightLimit` là interceptor chạy trước mọi interceptor khác, chỉ có ở monolith. Bản tách vẫn do gateway làm.
- Đường dẫn mới mặc định thuộc về đám đông. `InFlightLimitTests` so cách chia nhóm này với `infra/gateway/nginx.conf`, lệch là test đỏ.
- Người xem trực tiếp (SSE) chỉ chiếm chỗ lúc mở kết nối; sau đó đã có giới hạn riêng là 5.000 (`max-viewers`).
- `/mock-*` không tính, vì nó đóng vai cổng thanh toán và được app gọi giữa một request đã có chỗ.
- `app` có `restart: unless-stopped`, nên chết thì tự sống lại.

## Còn hở

- **Bản nhiều vùng tắt giới hạn cho đám đông** (`CROWD_LIMIT: 0` trong `compose.regions.yaml`). Cửa vào ở đó coi 503 là vùng hỏng và đẩy người xem sang vùng kia, nên từ chối bớt sẽ dồn họ sang đó. Đã sửa sau đó: cửa vào tự đếm ([báo cáo](2026-12-31-region-crowd.md)).
- Người gửi hay nhận thật chậm vẫn chiếm một chỗ suốt thời gian đó. Bản tách có nginx đứng trước đệm hộ, monolith thì không. Chưa đo.
- 5.000 người xem SSE cộng với đám đông trên cùng một app chưa đo.
- Người đang xếp hàng ở phòng chờ được tính là đám đông, khác bản tách (có cửa riêng). Chưa đo phòng chờ cùng lúc với đám đông trên monolith.
- Các số 200 và 300 lấy theo gateway, chưa thử số khác. Mỗi mức "trước" chỉ đo một lượt; k6 cùng máy với app.
- `bench-seats.sh` và `bench-waiting-room.sh` tắt giới hạn (`CROWD_LIMIT=0`) để giữ nguyên bài đo. Heap thì khác các batch cũ, nên không so số tuyệt đối.
