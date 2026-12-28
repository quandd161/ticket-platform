# Redis đầy vì hold: bao lâu sau bán lại được

- Ngày đo: 2026-12-28, batch `raw/20261228-redis-release/` (máy: `machine.json`)
- Chạy lại: `LABEL=after scripts/bench-redis-release.sh` (~3 phút mỗi bản code)
- Quyết định liên quan: [ADR-0027](../adr/0027-redis-memory-limit.md), mục 7

## Tóm tắt

- **Trước:** hold đã trả vẫn chiếm chỗ tới 1 giờ sau hạn. Redis đầy là ngừng bán, và nghỉ 75 giây vẫn đầy.
- **Sau:** hold đã xong rời Redis 10 giây sau khi vào Postgres. Cùng Redis đó nhận nhiều hold hơn mà không đầy.
- **Một lượt chaos test có kết quả xấu mà chưa giải thích được** (mục 3). Không khách nào mất tiền.

## 1. Cách đo

v3, một app, Redis thu nhỏ còn 128 MB (`maxmemory` 64 MB) để đầy được trong một phút. 60 khách giữ vé rồi trả lại liên tục trong 75 giây, mỗi lần một người mới.
Nghỉ 75 giây, rồi mua tiếp 10 giây. Mỗi bản code chạy một lần, liền nhau.

## 2. Kết quả

| | Trước | Sau |
|---|---|---|
| Hold nhận trong 75 giây | 129.998, rồi **đầy** (240 lần bị từ chối) | 157.527, **không đầy** |
| Mua tiếp sau khi nghỉ 75 giây | nhận 58, từ chối 1.200 | nhận 51.650, từ chối 0 |
| RAM đỉnh | 64 MB (chạm trần) | 51 MB |
| RAM sau khi nghỉ | 64 MB | 23 MB |
| Mỗi hold đã trả còn chiếm | ~500 byte | ~145 byte |
| Invariant | đúng | đúng |

- 145 byte còn lại là key chống trùng (`idem:`), ở lại tới hết hạn cũ. Bỏ sớm thì request gửi lặp nhận 201 cho một hold mới, rồi sổ lại từ chối hold đó.
- Hold **đang giữ** vẫn tốn khoảng 500 byte. Vé **đã bán** giữ thêm bộ đếm giới hạn của user tới khi đợt bán đóng.
- "Sau" không đầy trong 75 giây không có nghĩa là không bao giờ đầy: key chống trùng vẫn dồn lại.

## 3. Chaos test

Batch `raw/20261228-redis-release-chaos/`, mỗi kịch bản một lần.

| Kịch bản v3 | Hold (mất) | Trả tiền → có vé / hoàn | Invariant |
|---|---|---|---|
| Giết 1 trong 2 app | 1.022 (0) | 920 → 920 / 0 | đúng |
| Redis đầy 12 giây | 1.611 (0) | 1.450 → 1.450 / 0 | đúng |
| **Kafka chết, rồi Redis failover** | 1.641 (**612**) | 1.440 → 927 / **513** | **sai sau 90 giây** |

Dòng cuối xấu hơn hẳn lần đo ở P7 (mất 89, tự khớp lại). Mọi hold từ lúc Kafka chết trở đi không tới Postgres, dù Redpanda đã được bật lại. Ai trả tiền đều có vé hoặc được hoàn tiền, nhưng
kho ở Redis vẫn lệch với Postgres khi script ngừng chờ.

Đã tìm hiểu:

- Lặp lại kịch bản này 15 lần (6 lần có thêm tải CPU nền): **15/15 đúng**, mất 63–95 hold, yên sau 33–38 giây.
- Giết và bật lại riêng Redpanda 18 lần lúc đang bán: event thông lại sau 2–5 giây, không lần nào kẹt.
- Ở lượt xấu, Redpanda không chết nhưng dùng 48,8 giây CPU sau khi bật lại; ở lượt tốt chưa tới 1 giây. Cùng lúc đó máy đang khởi động nhiều container của dự án khác.

**Chưa biết nguyên nhân.** Thay đổi lần này không đụng tới Kafka hay relay, nhưng chưa đủ bằng chứng để loại trừ nó. `chaos.sh` giờ lưu log và trạng thái Kafka mỗi khi hệ thống không yên lại sau 90 giây,
nên lần sau gặp sẽ có dữ liệu.
