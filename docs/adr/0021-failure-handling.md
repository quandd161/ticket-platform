# ADR-0021: Khi một phần hạ tầng chết

- Trạng thái: Accepted — 2026-12-23
- Dữ liệu: [chaos test P7](../benchmarks/2026-12-23-p7-chaos.md)

## Bối cảnh

Kịch bản 5 (HANDOFF §8): giết từng thứ giữa lúc đang bán, rồi đối chiếu mọi điều đã hứa với khách (vé, đơn, tiền) với database. Lần chạy đầu tìm ra
các lỗi mà test chức năng và load test không thấy.

## Quyết định

1. **Bán vé thì ghi thẳng vào Postgres, cùng transaction với đơn, kể cả ở v3.** Trước đây v3 chỉ đổi hold thành `CONVERTED` ở Redis rồi chờ event đưa về
   DB. Redis failover đúng lúc event chưa đi thì cả trạng thái lẫn event mất, hold trong Postgres vẫn `ACTIVE`, và sweeper trả một vé đã bán về kho.
   Dòng hold là của riêng một khách nên việc ghi thêm này không tạo điểm nóng. Event tới sau không đổi gì.
2. **Postgres có tiếng nói cuối về việc bán.** Redis vừa failover có thể còn giữ một hold đã trả vé; Postgres từ chối thì khách được hoàn tiền.
3. **Không chờ mãi một máy đã biến mất.** Máy mất điện hay đứt mạng thì không ai báo đóng kết nối, và Linux mặc định đợi khoảng 15 phút.
   - Postgres: `socketTimeout` 30 giây, `connectTimeout` 3 giây.
   - Redis: `TCP_USER_TIMEOUT` và keepalive 5 giây (cần netty epoll).
4. **Địa chỉ IP chỉ nhớ 3 giây.** Máy khác lên thay dưới cùng tên thì phải hỏi lại DNS. JVM mặc định nhớ 30 giây; Lettuce dùng bộ phân giải riêng của netty,
   nhớ theo TTL của DNS server, nên phải bắt nó dùng của JVM.
5. **Mất Redis thì thử nối lại đều mỗi 0,5 giây.** Lettuce mặc định giãn dần tới 30 giây, nên Redis chết càng lâu thì app đứng thêm càng lâu sau khi nó đã
   sống lại.
6. **Đối soát kho không phụ thuộc bộ đếm event.** Failover có thể làm mất lần giảm `unsettled`; bộ đếm kẹt lớn hơn 0 và kho lệch mãi. Khi bộ đếm khác 0, job
   đối soát gửi một mốc đi cùng đường với event (Redis → Kafka → worker). Mốc tới nơi mà kho không đổi nghĩa là không còn gì đang bay, nên đặt bộ đếm về 0.

7. **App biến mất giữa transaction thì Postgres huỷ transaction đó sau 3 giây** (2026-12-29, `idle_in_transaction_session_timeout`, `DB_IDLE_TRANSACTION_TIMEOUT`). Trước đây khoá dòng kho bị giữ tới khi TCP phát hiện máy kia đã chết.
   Client nhận 503 và gửi lại. Instance treo có nhiều phiên cùng chờ khoá thì mỗi phiên vẫn giữ thêm 3 giây ([đo](../benchmarks/2026-12-29-inventory-instances.md) mục 3).
   Giữ vé đứng tránh được hẳn: mặc định `V2B_COMMIT_TOGETHER` không bắt khoá chờ app (ADR-0006).

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Redis `WAIT 1` sau mỗi lần giữ vé | Không mất hold, nhưng mỗi lần giữ vé chờ thêm một vòng mạng và Redis mất replica là ngừng bán |
| Ghi mỗi lần giữ vé vào Postgres rồi mới trả 201 | Là quay lại v2b: mất lý do dùng Redis |
| `statement_timeout` ở Postgres | Chỉ có tác dụng khi server còn sống để tự ngắt |
| Chỉnh `tcp_retries2` của hệ điều hành | Đúng chỗ, nhưng nằm ngoài app: quên ở một máy là lỗi quay lại |

## Hệ quả

- **v3 vẫn mất hold khi Redis failover.** Bản sao Redis là bất đồng bộ, nên những gì chưa sao chép thì mất. Nếu Kafka cũng chết trong lúc đó thì mất nhiều hơn.
  Khách mất hold không checkout được; ai đã trả tiền thì được hoàn. Không ai mất tiền, nhưng có người đã được báo giữ vé mà không có vé.
- Câu SQL nào chạy quá 30 giây sẽ bị cắt, kể cả migration. Khi cần thì đặt `DB_SOCKET_TIMEOUT=0`.
- Transaction nào ngừng gửi lệnh quá 3 giây sẽ bị huỷ: không tính toán lâu hay gọi service khác trong transaction. Khi cần thì đặt `DB_IDLE_TRANSACTION_TIMEOUT=0`.
- Câu SQL bị client bỏ có thể vẫn chạy xong ở server. Mọi thao tác đã idempotent nên gửi lại là an toàn.
- Chuyển sang replica trong test là do script làm. Chạy thật cần Redis Sentinel và Patroni (hoặc dịch vụ quản lý sẵn); chưa làm.
- Chưa thử: hai máy cùng tưởng mình là primary (split brain), đĩa đầy, đồng hồ lệch.

## Kiểm chứng

`scripts/chaos.sh`. Không cần giết gì: `RedisOrderFlowTests` (mục 1, 2) và `RedisHoldServiceTests` (mục 6), `IdleTransactionTests` (mục 7).
