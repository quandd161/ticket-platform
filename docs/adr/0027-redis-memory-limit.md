# ADR-0027: Khi Redis đầy

- Trạng thái: Accepted — 2026-12-24
- Bổ sung 2026-12-28: mục 7 ([số đo](../benchmarks/2026-12-28-redis-release.md))
- Dữ liệu: [đo Redis đầy](../benchmarks/2026-12-24-redis-full.md), [cảnh báo đến sớm bao nhiêu](../benchmarks/2026-12-24-redis-alert.md)

## Bối cảnh

Redis không có `maxmemory`, chỉ có giới hạn RAM của container. Đầy thì hệ điều hành giết nó. Docker bật lại, Redis nạp AOF; nếu
bộ nhớ vẫn tiếp tục bị chiếm thì nó lại bị giết. Ở v3, khách đã trả tiền trong lúc đó thì kẹt.

Đặt `maxmemory` thì Redis từ chối ghi thay vì chết. Nhưng "từ chối ghi" gồm cả những lệnh **giải phóng** bộ nhớ và kho: trả vé, chốt bán, đánh dấu đã ghi sổ, và
khoá của `EventRelay`. Relay mất khoá lúc Redis đầy thì không lấy lại được, stream không vơi, và không event nào tới Postgres nữa.

## Quyết định

1. **`maxmemory` = nửa RAM của container**, tính lúc khởi động từ `mem_limit` (`infra/redis/start.sh`). Chỉ còn một con số phải chỉnh là `REDIS_MEMORY`.
   Ghi lại AOF thì Redis fork, và mỗi trang nhớ bị sửa trong lúc đó tồn tại hai bản, nên cần chừa nhiều hơn mức 75–80% hay được khuyên:
   đo được 60% là đã bị giết ở container 512 MB. AOF buffer cũng nằm ngoài `maxmemory`.
2. **`noeviction`.** Kho, hold, giới hạn mỗi user và hàng đợi nằm trong Redis. Xoá bớt để lấy chỗ là mất vé của khách hoặc cho mua quá giới hạn.
3. **Đầy thì từ chối việc mới, việc dở dang vẫn đi tới cùng.**

   | Từ chối (503) | Vẫn chạy (`#!lua flags=allow-oom`) |
   |---|---|
   | Giữ vé mới, chiếm quota cho hold ghế (v3) | Checkout, chốt bán, huỷ, hết hạn, trả vé đã bán |
   | Vào hàng đợi | Cho người trong hàng đi vào |
   | Nạp kho lần đầu, mốc đối soát | Relay giữ khoá, ghi sổ, từ chối hold thừa, sửa kho lệch |

   Các script ở cột phải thêm rất ít, và số lần chạy bị chặn bởi số hold đã có. Script giữ vé cũ không cần sửa: Redis kiểm tra ở lệnh ghi đầu tiên, nên hoặc
   chưa trừ gì, hoặc làm trọn vẹn. Gửi lại request cũ thì vẫn nhận lại hold cũ.
4. **Lỗi `OOM` của Redis thành `503 overloaded`**, trước đây là 500. Chưa có gì được ghi nên client cứ gửi lại cùng Idempotency-Key.
5. **Tắt RDB (`save ""`).** Đã có AOF. RDB thêm những lần fork không cần, và một lần fork hỏng làm Redis từ chối **mọi** lệnh ghi, kể cả cột bên phải.

6. **Báo trước theo đà tăng** (`infra/prometheus/alerts.yml`): đã dùng quá nửa và cứ thế này thì đầy trong 10 phút. Ở tốc độ bán nhanh nhất, nó đến trước lúc đầy 73 giây,
   còn ngưỡng 80% chỉ đến trước 18 giây. Ngưỡng 80% vẫn giữ cho trường hợp tăng chậm. Không lấy được số liệu cũng là một cảnh báo.
7. **Hold đã xong thì sớm rời Redis.** Khi event cuối (trả, hết hạn, bán) đã ghi vào Postgres, hash của hold chỉ ở lại thêm 10 giây (`KEEP_AFTER_SETTLED`); vắng nó thì mọi
   đường đọc hỏi Postgres. Bộ đếm quota về 0 thì xoá. Hai ngoại lệ:
   - Key chống trùng (`idem:`) ở lại đủ hạn. Postgres có `UNIQUE (user, key)` nhưng ghi sau, nên bỏ sớm thì bản gửi trùng nhận 201 rồi mới bị sổ từ chối.
   - Hold bị sổ từ chối cũng ở lại: Postgres không có dòng nào của nó.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| `volatile-lru` / `volatile-ttl` | Hold, quota và key chống trùng đều có TTL, nên chính chúng bị xoá |
| Redis riêng cho rate limit và phòng chờ | Đúng khi chạy thật ở quy mô lớn, để hàng đợi không ăn vào chỗ của kho. Thêm một thứ phải vận hành, và v3 vẫn tự làm đầy Redis của nó được |
| App tự ngừng nhận hold khi dùng quá 80% | Thêm một ngưỡng thứ hai mà vẫn cần `maxmemory` ở dưới |
| `maxmemory` ghi thẳng trong compose | Đổi `REDIS_MEMORY` mà quên nó là quay lại bị giết |

## Hệ quả

- **Dung lượng dùng được giảm còn một nửa:** 1.536 MB chứa khoảng 1,5 triệu hold.
- **Đầy vì hold thì vơi trong khoảng một phút** khi khách trả vé, trước đây là hơn một giờ. Đầy vì hold đang giữ và vé đã bán thì không tự vơi: nới RAM bằng
  `docker update --memory ... --memory-swap ...` rồi `redis-cli config set maxmemory ...`, không cần khởi động lại. Hold đã xong còn tốn ~145 byte (key chống trùng).
- **Cảnh báo chỉ hiện trên Prometheus và Grafana**, chưa gửi cho ai. Chạy thật cần Alertmanager và một nơi nhận. Đợt bán dừng đột ngột ở trên 50% thì báo thừa khoảng 45 giây.
- Rate limit cũng cần ghi, nên Redis đầy thì nó cho qua ([ADR-0015](0015-identity-and-rate-limit.md)). Lúc đó request mới vẫn bị Redis từ chối ở bước giữ vé.
- Các script `allow-oom` có thể vượt `maxmemory` một chút. Kafka chết lâu trong lúc Redis đầy thì phần vượt là event chờ gửi của các hold đã có.
- Đổi `mem_limit` lúc đang chạy thì `maxmemory` không tự đổi theo tới lần khởi động sau.

## Kiểm chứng

`RedisHoldServiceTests` (Redis đầy: từ chối hold mới, việc cũ đi tới cùng, relay lấy lại khoá, đối soát sửa được kho;
hold đã xong rời Redis mà mọi câu trả lời vẫn như cũ), `WaitingRoomTests`, `ProblemHandlerTests`.
Cả hệ thống: `SCENARIOS="v3:redis-full" scripts/chaos.sh`. Mức 50%: `scripts/bench-redis-headroom.sh`.
Cảnh báo: `infra/prometheus/alerts.test.yml` (lệnh chạy ở đầu file) và `scripts/bench-redis-alert.sh`.
Hold rời Redis: `scripts/bench-redis-release.sh`.
