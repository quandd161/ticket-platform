# Huỷ suất diễn và trả vé

- Ngày đo: 2026-12-24, batch `raw/20261224-cancel/`. Hai batch hỏng vì máy (§5): `raw/20261224-cancel-noisy/`, `raw/20261224-cancel-slow-disk/`
- Chạy lại: `scripts/bench-cancel.sh` (~15 phút, chưa kể lúc chờ ổ đĩa), `PART=sale|rush|crash` để chạy một phần
- Quyết định liên quan: [ADR-0026](../adr/0026-cancel-reschedule-return.md)

## Tóm tắt

- **Bấm huỷ mất 10–71 ms, dù suất diễn có 50.000 đơn.** Toàn bộ 100.000 vé chết sau 5–22 giây, và cổng nhận đủ 50.000 lệnh hoàn sau khoảng 93 giây.
- **Giết app hai lần giữa lúc hoàn: không khoản nào thiếu, không khoản nào hoàn hai lần.**
- Suất diễn khác đang bán cùng lúc không mất đơn nào, nhưng chậm đi rõ: p99 của trọn một lần mua từ 26–29 ms lên 280–602 ms.
- 10.000 người trả vé cùng lúc: ~230 vé/giây, p99 3,5 giây, kho cộng đúng từng vé. Trần là CPU của Postgres.

App 2 CPU / 1 GB, Postgres 2 CPU, chiến lược v2b. Có sẵn 500.000 đơn cũ, vì job huỷ quét cả bảng `orders`. Cổng giả lập nằm chung app và chung database nên số đo gồm cả phần việc của cổng, và
độ trễ mạng tới cổng là 0.

## 1. Huỷ 50.000 đơn trong lúc suất khác đang bán

Suất diễn B bán đều 60 đơn/giây trong 30 giây; suất A bị huỷ ở giây thứ 6. Ba vòng, đổi thứ tự.

| Suất B | p50 | p99 | Lâu nhất | Đơn bán được | CPU app / Postgres |
|---|---|---|---|---|---|
| Lúc yên | 13 · 13 · 13 ms | 29 · 27 · 26 ms | 96 · 38 · 34 ms | 1.801 · 1.801 · 1.800 | 28 / 19 s |
| Đang huỷ suất A | 86 · 15 · 126 ms | **280 · 329 · 602 ms** | 406 · 611 · 884 ms | 1.801 · 1.801 · 1.800 | 38 / 45 s |

Tính từ lúc bấm huỷ suất A:

| Mốc | Vòng 1 | Vòng 2 | Vòng 3 |
|---|---|---|---|
| Request huỷ trả lời | 0,01 s | 0,04 s | 0,07 s |
| Đơn cuối thành `REFUNDED`, vé cuối chết | 8,5 s | 5,3 s | 22,1 s |
| Cổng nhận lệnh hoàn đầu tiên | 10,4 s | 12,4 s | 2,9 s |
| Cổng nhận một nửa | 59 s | 57 s | 50 s |
| Cổng nhận hết | 92 s | 94 s | 92 s |

- **Không đơn nào của suất B bị lỗi hay bị bỏ**, nhưng người mua thấy chậm. Postgres dùng trung bình ~1,5 trong 2 CPU, lúc yên là ~0,6.
- Lệnh hoàn đi khoảng 600 mỗi giây. Job hoàn tiền chạy mỗi 30 giây, nên lệnh đầu tiên có thể phải chờ tới 30 giây.
- Vòng 3 chậm hơn ở bước đổi trạng thái (22 giây) vì job hoàn tiền bắt đầu ngay ở giây thứ 3 và hai việc tranh nhau Postgres.
- Mỗi lần quét bảng `orders` (~700.000 đơn) để tìm đơn cần hoàn hết 0,2–0,3 giây, và job quét vài lần cho mỗi suất bị huỷ. Có lần 6,9 giây, ở batch mà ổ đĩa đang chậm. Đổi lại, đường mua không phải
  nuôi thêm một index.
- **Thư đến chậm hơn tiền rất nhiều.** Mỗi đơn có hai thư (báo huỷ, báo đã hoàn), gửi 200 thư/giây: 100.000 thư mất hơn 8 phút (suy ra). Cuối batch còn 263.000 thư trong hàng. Thư báo vé của suất
  khác có mức ưu tiên cao hơn nên không phải chờ.

## 2. Giết app giữa lúc hoàn tiền

Suất diễn 25.000 đơn, `docker kill` hai lần.

| Lúc bị giết | Đơn chưa xử lý | Đơn đã `REFUNDED` | Lệnh hoàn cổng đã nhận | Cổng nhận rồi mà ta chưa kịp ghi |
|---|---|---|---|---|
| Lần 1 | 17.000 | 8.000 | 0 | 0 |
| Lần 2 | 0 | 25.000 | 12.876 | **8** |

- 8 lệnh cuối là chỗ nguy hiểm nhất: app chết giữa lúc cổng trả lời và lúc ghi lại. App gửi lại cùng mã, cổng nhận ra lệnh cũ.
- Mọi khoản được hoàn xong sau 124 giây kể từ lúc bấm, gồm cả hai lần khởi động lại.
- Cả bốn lần chạy benchmark này, kể cả các batch hỏng vì máy, đều cho kết quả đúng: 0 khoản hoàn hai lần, 0 khoản thiếu.

## 3. 10.000 người trả vé cùng lúc

Dời suất diễn, rồi 200 kết nối trả 10.000 vé, tất cả về cùng một dòng kho.

| Vé/giây | p50 | p99 | Lâu nhất | Lỗi | CPU app / Postgres |
|---|---|---|---|---|---|
| 231 | 612 ms | 3,5 s | 6,7 s | 2 (`503`, gửi lại được) | 37 / 88 s |

- 9.998 vé trả thành công thì đúng 9.998 vé về kho.
- **Postgres dùng hết 2 CPU.** Mỗi vé tốn khoảng 8,8 ms CPU Postgres, gần bằng một lần mua trọn vẹn (~10 ms). Con số này gồm cả việc gửi hoàn tiền, cổng giả lập và thư chạy cùng lúc; chưa tách riêng.
- Dòng kho là nơi chờ lâu nhất: `UPDATE ga_inventory` trung bình 26 ms, các câu khác dưới 3 ms.
- Đo một lượt. 200 kết nối liên tục là tình huống xấu; người thật trả vé rải ra trong 14 ngày.

## 4. Kiểm tra cuối

Trên cả 7 suất diễn của batch: invariant đúng, `check-invariants-payment.sql` không có dòng nào, đối chiếu sao kê 204.206 giao dịch với 0 khoản lệch, 0 khoản hoàn hai lần, 0 lệnh hoàn thiếu.

## 5. Vì sao phải đo bốn lần

| Batch | Chuyện gì | Xử lý |
|---|---|---|
| 1 (`-noisy`) | Lượt "yên" thứ hai có p50 7,7 giây. Trong lúc đó một dự án khác trên máy cũng chạy tải | Chỉ giữ để làm bằng chứng cho phần đúng/sai |
| 2 (không giữ lại) | Máy yên mà lượt "yên" vẫn có p99 5,6 giây, nên lý do ở batch 1 chưa đủ | Lấy mẫu Postgres: mọi câu ghi đều chờ fsync WAL |
| 3 (`-slow-disk`) | Thêm một que đo fsync độc lập: 0,6 ms lúc tốt, 10–29 ms lúc xấu, kể cả trước khi huỷ gì | Ổ SSD của máy này tự chậm từng đợt, cả khi không có tải (đo được 11 ms) |
| 4 (báo cáo này) | Script đợi fsync về dưới 2 ms rồi mới đo mỗi lượt | Ba lượt "yên" lệch nhau 3 ms |

- Khi fsync ở mức 29 ms, trả vé chỉ còn 62 vé/giây và 9% bị lỗi. **Dòng kho nóng chỉ nhanh bằng ổ đĩa**: mỗi vé giữ khoá dòng tới khi COMMIT xuống đĩa.
- Chưa biết vì sao ổ chậm từng đợt (có thể do nó dọn dẹp bên trong). Các benchmark cũ của dự án không đo fsync, nên một phần dao động ±20–30% ghi nhận trước đây có thể đến từ đây; chưa kiểm chứng.

## 6. Lỗi tìm thấy và đã sửa trong lúc làm

| Lỗi | Hậu quả nếu để lại |
|---|---|
| Dashboard đọc cột `refunded_amount` như số bắt buộc, còn dòng cũ trong Kafka chưa có cột này | Mọi đơn ghi trước khi nâng cấp bị bỏ qua, doanh thu trên dashboard sai |

## 7. Chưa đo

Cổng có độ trễ mạng thật; huỷ khi chạy tách service hoặc với v3 (mới có test đúng/sai); nhiều suất diễn bị huỷ cùng lúc; suất diễn nhiều vé đã bán lại.
