# Đối chiếu với sao kê của cổng thanh toán

- Ngày đo: 2026-12-24, batch `raw/20261224-statement/`, `raw/20261224-statement-sale/` và `raw/20261224-statement-outage/`
- Chạy lại: `scripts/bench-statement.sh` (~5 phút), `PART=outage SCENARIOS="kill-nowait split-nowait kill" scripts/bench-regions.sh` (~7 phút)
- Quyết định liên quan: [ADR-0025](../adr/0025-gateway-statement.md)

## Tóm tắt

- **Sau khi mất vùng, đối chiếu tìm ra đúng số khách mất tiền**: 21 và 126, bằng con số k6 đếm từ phía khách. Hoàn xong thì không còn ai mất trắng.
- Vùng chết mà có chờ bản sao (cách đang dùng): 0 khoản lệch, không báo nhầm.
- Một triệu giao dịch mất ~15 giây. App chỉ giữ một trang trong RAM.
- Chạy giữa lúc bán cao điểm thì p99 của việc giữ vé tăng ~60 ms, còn đối chiếu chậm đi khoảng 6 lần.

## 1. Tìm khách mất tiền sau khi mất vùng

40 khách mua liên tục 35 giây, phá vùng ở giây 15, như [benchmark nhiều vùng](2026-12-24-multi-region.md) §4. Khi yên thì chạy đối chiếu trên vùng còn lại, duyệt hoàn mọi khoản `UNKNOWN`,
rồi đối chiếu lại. "Kiểu thường" là sao chép không chờ.

| Tình huống | Khách đã trả tiền | Mất trắng (đếm từ phía khách) | Đối chiếu thấy | Đã hoàn | Mất trắng sau đó |
|---|---|---|---|---|---|
| Vùng chủ chết, kiểu thường | 364 | 21 | **21** | 21 | **0** |
| Mạng đứt, kiểu thường | 402 | 126 | **126** | 126 | **0** |
| Vùng chủ chết, có chờ (đang dùng) | 324 | 0 | **0** | — | 0 |

- Hai nguồn đếm độc lập: k6 ghi lại từng lượt trả tiền thành công của khách; đối chiếu chỉ biết sao kê và sổ của vùng còn lại.
- Invariant trong database vẫn "đúng" ở cả ba lần, kể cả lần mất 126 khách.
- **Khách được trả lại tiền chứ không có lại vé**, và không có thư báo, vì vùng còn lại không biết họ là ai.

## 2. Chi phí theo số giao dịch

App 2 CPU / 1 GB, Postgres 2 CPU. Mỗi cỡ chạy một lần với sổ khớp hết, một lần có gài 100 khoản lệch thuộc 4 loại. Cổng giả lập chung app và chung database nên CPU gồm cả phần của cổng;
độ trễ mạng tới cổng là 0.

| Giao dịch | Khớp hết | Gài 100 khoản lệch | CPU app / Postgres | Bảng tạm |
|---|---|---|---|---|
| 10.000 | 0,17 s | 0,48 s | 0,2 / 0,1 s | 1 MB |
| 100.000 | 1,6 s | 1,7 s | 1,8 / 1,1 s | 10 MB |
| 1.000.000 | 15,1 s | 13,2 s | 7,6 / 12,4 s | 100 MB |

(CPU là của lượt khớp hết.)

- Mọi lượt đều tìm ra đúng 100 khoản đã gài, đủ 25 khoản mỗi loại, và 0 khoản khi sổ khớp.
- RAM của app gần như không đổi (336 → 347 MB): app chỉ giữ một trang 1.000 dòng, phần còn lại nằm ở Postgres.
- **Với cổng thật thì độ trễ mạng quyết định.** Một triệu giao dịch là 1.000 trang đọc nối tiếp; cổng trả lời mất 100 ms thì riêng phần chờ đã thêm ~100 giây (suy ra, chưa đo).

**Mất hẳn 5.000 đơn trong 100.000:** đối chiếu 8,5 giây, vì mỗi khoản được hỏi lại riêng. Hoàn 5.000 khoản, mỗi lần duyệt 500: 12,3 giây, không khoản nào hỏng.

## 3. Chạy giữa lúc đang bán

64 khách giữ vé rồi checkout liên tục 15 giây, bảng có sẵn một triệu giao dịch, đối chiếu bắt đầu cùng lúc với đợt bán. Hai batch, mỗi batch ba vòng, đổi thứ tự.

| | Đơn/giây, batch 1 | Đơn/giây, batch 2 | Giữ vé p99 (cả 6 lượt) |
|---|---|---|---|
| Không đối chiếu | 361 · 353 · 350 | 376 · 415 · 416 | 301–363 ms |
| Có đối chiếu | 326 · 320 · 333 | 391 · 392 · 324 | **366–397 ms** |

- **p99 tăng khoảng 60 ms**: cả 6 lượt có đối chiếu đều chậm hơn cả 6 lượt không.
- Số đơn/giây trung bình giảm khoảng 8% ở cả hai batch, nhưng ở batch 2 các lượt chồng lên nhau, nên con số này gần mức nhiễu.
- **Đối chiếu bị chậm lại nhiều hơn việc bán.** Postgres đã hết 2 CPU, nên trong 15 giây bán nó chỉ đọc được 134.000–159.000 trong một triệu dòng, tức ~10.000 dòng/giây thay vì
  ~65.000 lúc máy rảnh. Nếu đợt bán kéo dài thì một lượt mất cỡ 100 giây (suy ra, chưa đo).
- Vì vậy số ở đây chỉ nói về lúc **đọc** sao kê. Bước so hai bảng rơi vào lúc đã ngừng bán, nên chưa biết nó ảnh hưởng thế nào.
- Batch 1 (`20261224-statement/sale-*`) không ghi tiến độ; bản đầu của báo cáo vì thế kết luận sai rằng một lượt chỉ ảnh hưởng 15 giây. Batch 2 (`20261224-statement-sale/`) đo lại có ghi.

## 4. Lỗi tìm thấy và đã sửa

| Lỗi | Hậu quả |
|---|---|
| Bản đầu đọc sổ một lần rồi hỏi cổng. Khoản được hoàn xong đúng giữa hai việc đó trông như "cổng đã hoàn mà khách vẫn giữ vé" | Báo động giả, tự mất ở lần chạy sau. Giờ đọc lại sổ sau khi cổng trả lời, đổi thì xem lại |

Tìm ra nhờ mutation test: đảo thứ tự hỏi cổng và đọc sổ mà không test nào hỏng, nên phải xem lại lý lẽ về thứ tự và thấy nó sai với hoàn tiền.

## 5. Chưa đo

- Bước so hai bảng trong lúc đang bán (xem §3).
- Mỗi kịch bản mất vùng và mỗi cỡ dữ liệu chỉ chạy một lần. Số khách mất phụ thuộc đúng lúc phá, không phải con số cố định.
- Chưa đo với cổng chậm hoặc hay lỗi, và chưa đo khoản trả người bán lại ở quy mô lớn (phần đó giữ danh sách trong RAM của app).
- Cổng giả lập trả sao kê gần như tức thì. Cổng thật thường chỉ có sao kê sau vài giờ hoặc cuối ngày, nên khách sẽ chờ lâu hơn.
