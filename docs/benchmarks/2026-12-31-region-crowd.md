# Bản nhiều vùng với hàng nghìn kết nối

- Ngày đo: 2026-12-31, batch `raw/20261231-region-crowd/` (máy: `machine.json`)
- Chạy lại: `PART=crowd scripts/bench-regions.sh` (~1,5 phút mỗi lượt; `RUNS="browse:5000:65535"` là gần như không giới hạn)
- Quyết định: [ADR-0024](../adr/0024-multi-region.md) mục 13. Cùng loại bài đo với [monolith](2026-12-30-monolith-limit.md)

## Tóm tắt

- Mỗi cửa vào giờ chỉ cho 200 request của đám đông vào mỗi app cùng lúc, quá thì trả 503 ngay. Người đã giữ được vé không bị đếm ở cửa vào.
- **Không giới hạn thì app ở vùng vn chết trong ba trên bốn lượt**, và gần như không ai mua được vé. Có giới hạn thì sống cả bốn, mọi người vào được đều mua xong.
- **Đám đông không còn tràn sang vùng kia.** Với 2.000 người xem, vùng eu từng tốn 23 CPU-giây làm thay; giờ là 0,3.

## Kết quả

Đám đông vào cửa vn, suất diễn thuộc cụm 1 (ghi ở vn). Cùng lúc đó 30 người mỗi giây mua trọn vẹn. App 1,5 CPU, RAM 640 MB (heap 320 MB), v2b, hai vùng cách nhau 180 ms, JVM đã nóng. Mỗi lượt 30 giây, mỗi mức một lượt.

| Đám đông | Giới hạn | Việc xong mỗi giây | Mua xong | Một lượt mua p50 / p99 (giây) | App vn | CPU-giây ở eu |
|---|---|---|---|---|---|---|
| 2.000 xem | không | 4.268 | 901/901 | 1,0 / 3,5 | sống | **23,1** |
| | **200** | 8.291 | 901/901 | 0,6 / 4,9 | sống | 0,3 |
| 5.000 xem | không | 3.839 rồi về 0 | 5/602 | – | **chết** | 10,9 |
| | **200** | 8.930 | 901/901 | 1,1 / 4,9 | sống | 0,3 |
| 2.000 giữ vé | không | 599 rồi về 0 | 127/664 | – | **chết** | 0,3 |
| | **200** | 613 | 901/901 | 5,1 / 23,5 | sống | 0,3 |
| 5.000 giữ vé | không | 138 rồi về 0 | 0/600 | – | **chết** | 0,3 |
| | **200** | 717 | 875/875 | 6,8 / 29,0 | sống | 0,3 |

- Invariant đúng ở mọi lượt app còn sống. App chết thì chưa kiểm tra được.
- Lượt giữ vé đầu tiên vẫn may rủi như ở monolith: 1% người mua mất hơn 23–29 giây.
- Ở lượt 5.000 người xem không giới hạn, ổ đĩa chậm giữa chừng (`slowPct` 54,7). Hai lượt chết còn lại thì ổ khoẻ, nên ổ đĩa không phải nguyên nhân chung.
- Chưa xem log lúc app chết. Nhiều khả năng là hết heap như [`inventory` và `core`](2026-12-30-many-connections.md), vốn cũng có heap 320 MB.
- CPU của app vn là số âm ở ba lượt đó, vì bộ đếm mất theo container.

## Vì sao đếm ở cửa vào, không đếm trong app

Monolith đã biết tự từ chối (`InFlightLimit`), nhưng ở đây cách đó phản tác dụng. App trả 503 thì cửa vào tưởng app hỏng, ngừng gửi cho nó 2 giây và đẩy người xem sang vùng kia. nginx không phân biệt được "đang đông" với "database chết", vì cả hai đều là 503.

Cửa vào tự từ chối thì không có sự nhầm lẫn đó, và nó vẫn chuyển vùng được khi app hỏng thật.

## Đo hỏng, đã bỏ

Hai lượt đầu bị bỏ: một lượt chạy khi hai container của dự án khác đang khởi động lại liên tục, một lượt bị SSD chậm giữa chừng (770 rồi còn 120 vé mỗi giây). Script giờ chờ ổ khoẻ trước mỗi lượt và ghi `slowPct`.

## Còn hở

- Người gửi yêu cầu thật chậm vẫn chiếm một chỗ suốt thời gian đó.
- Chưa đo đám đông vào cùng lúc từ cả hai vùng, hay đông đúng lúc chuyển vùng (một vùng phải gánh cả hai cụm).
- `app` ở `compose.regions.yaml` không tự khởi động lại khi chết.
