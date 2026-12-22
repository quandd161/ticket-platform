# Benchmark 2026-12-22 — P2 v3: Redis Lua + Kafka + worker ghi DB

## Kết luận

- **Còn vé (A):** v3 đạt median 5.271 req/s, so với v2b 1.129 và v2c (16 bucket) 1.222. p99 115 ms so với 840 và 738 ms.
- **Bán vượt cung (B):** v3 đạt median 10.663 req/s, so với 6.755 và 5.097.
- **Tải lên Postgres giảm mạnh:** thời gian chạy câu lệnh DB mỗi request ở A giảm từ 14–22 ms (phần lớn là chờ lock) còn
  0,07–0,10 ms; ở B số câu lệnh mỗi request giảm từ 3,42 còn 0,09–0,16.
- Không oversell ở lần đo nào. Sau mỗi lần đo, Redis và DB khớp nhau.
- **Đổi lại, 201 được trả trước khi hold nằm trong Postgres.** So sánh này không cùng mức bền dữ liệu: v2 chỉ trả 201
  sau khi commit có fsync, v3 dựa vào Redis AOF `everysec`, tức là có thể mất khoảng 1 giây hold khi Redis chết.

## Phương pháp

`scripts/bench-ga.sh`, 200 VU, app 2 CPU, Postgres 2 CPU, Redis 1 CPU, Redpanda 1 CPU, 3 lần đo mỗi cấu hình sau khi khởi
động lại app và warm-up 10.000 request. Máy `may-chinh`. Với v3, script chờ DB bắt kịp (`unsettled = 0`) rồi mới kiểm tra
invariant; số câu lệnh DB được tính tới lúc đó. Chỉ so trong cùng một bảng.

### A — còn vé (70.000 vé / 60.000 request, `raw/p2-v3-A-contention/`)

| Cấu hình | req/s (3 lần) | **Median** | p50 / p99 ms (median) | Câu lệnh DB / request | Thời gian DB / request |
|---|---|---|---|---|---|
| v2b+precheck | 792 / 1.129 / 1.222 | **1.129** | 114 / 840 | 8,0 | 14,0–22,4 ms |
| v2c, 16 bucket | 1.042 / 1.222 / 1.834 | **1.222** | 106 / 738 | 8,0 | 2,4–3,3 ms |
| v3 | 2.350 / 5.271 / 7.896 | **5.271** | 27 / 115 | 1,0 | 0,07–0,10 ms |

### B — bán vượt cung (10.000 vé / 120.000 request, `raw/p2-v3-B-oversubscribed/`)

| Cấu hình | req/s (3 lần) | **Median** | p50 / p99 ms (median) | Câu lệnh DB / request |
|---|---|---|---|---|
| v2b+precheck | 3.523 / 6.755 / 7.280 | **6.755** | 18 / 244 | 3,42 |
| v2c, 16 bucket | 2.794 / 5.097 / 6.196 | **5.097** | 22 / 301 | 3,42 |
| v3 | 2.841 / 10.663 / 11.099 | **10.663** | 13 / 83 | 0,09–0,16 |

## Phân tích

1. **Đường nóng không còn đụng Postgres.** Mỗi request giữ vé là một Lua script. Request hết vé cũng bị chặn ở Redis.
2. **Gộp lô xoá điểm nóng ở DB.** Ở A, 60.000 hold được ghi bằng 169–268 lô, nên dòng `ga_inventory` chỉ bị UPDATE
   169–268 lần thay vì 60.000 lần. Câu lệnh DB còn lại (~1 mỗi hold) có lẽ là kiểm tra khoá ngoại của `hold_item`; chưa
   kiểm chứng.
3. **Worker theo kịp ở mức tải này**: DB đã bắt kịp ngay khi k6 kết thúc. Chưa đo tải đủ dài để thấy độ trễ tích luỹ.
4. **Trần kế tiếp có thể là CPU của app** (tới 96–99% ở các lần đo đầu). Chưa kiểm chứng.

## Thử lỗi: `kill -9` app giữa lúc bán

Redis đã nhận 2.549 hold, trong đó 1.913 chưa được đánh dấu là đã ghi DB. App lên lại và ghi đủ trong khoảng 1 giây: DB có đúng 2.549
hold, Redis = DB, không trùng dù event được gửi lại. 44 hold trong số đó client chưa nhận được 201; chúng hết hạn như
bình thường, hoặc client gửi lại cùng Idempotency-Key sẽ nhận lại đúng hold.

**Chưa thử:** Redis chết, Redpanda chết, Postgres chết lâu, chạy nhiều instance app.

## Hạn chế

- Lần đo đầu luôn chậm nhất, và v3 ở A vẫn đang tăng qua ba lần, nên median của v3 chưa phải mức ổn định.
- Lần đo nhanh nhất của v3 chỉ dài 9–13 giây: số k6 dùng được, số Prometheus chỉ để tham khảo.
- `raw/p2-v3-A-noisy/`, `raw/p2-v3-B-noisy/`: lượt đo trước, không dùng để so sánh. v2b dao động 292–1.026 (A) và
  1.110–6.702 (B) không rõ lý do; batch A dừng trước khi tới v3.
