# P1 `campaign` — chi phí của giờ mở bán và giới hạn mỗi user trên đường giữ vé

- Ngày: 2026-12-22, máy `may-chinh` (i3-13100, 8 CPU; Postgres 2 CPU, app 2 CPU). Máy có 16 container khác đang chạy.
- "Trước" = image build từ `a1db8a2`. "Sau" = cùng code cộng module `campaign` ([ADR-0009](../adr/0009-sale-phase-and-user-quota.md)).
- Kịch bản: còn vé suốt lượt chạy, 200 VU, mỗi user một request giữ một vé. v2b 30.000 request, v3 60.000 request.
- Mỗi lượt khởi động lại app rồi warm-up 10.000 request. Thứ tự: trước–sau, sau–trước, trước–sau.
- Dữ liệu: [`raw/p1-campaign-v2b`](raw/p1-campaign-v2b), [`raw/p1-campaign-v3`](raw/p1-campaign-v3).

## Kết quả

| Chiến lược | Bản | req/s từng lượt | Median req/s | p50 ms | p99 ms | Câu lệnh DB / request |
|---|---|---|---|---|---|---|
| v2b+precheck | trước | 1.154 / 1.295 / 1.225 | 1.225 | 106 | 851 | 8,0 |
| v2b+precheck | sau | 785 / 764 / 769 | 769 | 185 | 1.111 | 10,0 |
| v3 | trước | 1.984 / 2.247 / 1.879 | 1.984 | 95 | 276 | 1,03 |
| v3 | sau | 1.880 / 2.034 / 2.105 | 2.034 | 90 | 311 | 2,03 |

Không lượt nào oversell. Invariant đúng ở cả 12 lượt, gồm cả kiểm tra quota ở các lượt "sau".

## Đọc kết quả

- **v2b chậm đi khoảng 37%.** Ba lượt "sau" đều thấp hơn hẳn ba lượt "trước", nên đây không phải nhiễu.
- **v3 không thấy chênh lệch.** Hai nhóm chồng lên nhau. Quota chỉ thêm vài lệnh trong Lua, còn phần ghi DB được gộp lô
  (358 câu cho 60.000 hold ở lượt 1). App dùng 88–99% CPU được cấp, nên chi phí nhỏ ở Redis hay DB không lộ ra.
- v2b có thêm hai câu lệnh mỗi request: upsert `user_purchase` (trung bình 0,36 ms) và một câu kiểm tra khoá ngoại do Postgres
  tự chạy. `pg_stat_statements` ghi câu sau dưới tên bảng `venue`; số lần gọi khớp với khoá ngoại trỏ tới `sale_phase`.
- Upsert chạy trước khi khoá dòng kho, nhưng thời gian trung bình của câu trừ kho vẫn tăng từ 14,4 lên 19,6 ms (lượt 1).

## Chưa giải thích được

Hai câu lệnh thêm chỉ tốn khoảng 0,4 ms, không đủ để tự nó giải thích mức giảm 37%. Hai giả thuyết, **chưa kiểm chứng**:

1. Postgres đã chạm trần 2 CPU ở kịch bản này (xem [báo cáo v2c](2026-12-22-p2-v2c-buckets.md)), nên thêm việc là giảm throughput.
2. Mọi hold cùng khoá chia sẻ một dòng `sale_phase` khi kiểm tra khoá ngoại, tạo thêm một điểm nóng.

Cách thử: chạy lại với `POSTGRES_CPUS=4`, và một lượt bỏ khoá ngoại `user_purchase → sale_phase`.

## Giới hạn

- App vừa khởi động lại trước mỗi lượt, nên JVM chưa nóng hẳn. Vì vậy số v3 ở đây (~2.000) thấp hơn
  [báo cáo v3](2026-12-22-p2-v3-redis-kafka.md); không so hai báo cáo với nhau.
- Chưa đo kịch bản bán vượt cung, kịch bản nhiều request từ cùng một user, và chi phí lúc trả vé.
