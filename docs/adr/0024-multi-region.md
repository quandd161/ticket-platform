# ADR-0024: Nhiều vùng

- Trạng thái: Accepted — 2026-12-24
- Liên quan: [ADR-0011](0011-payment-webhook-and-reconciliation.md), [ADR-0016](0016-split-services.md), [ADR-0018](0018-qr-tickets-and-gate.md), [ADR-0021](0021-failure-handling.md)
- Dữ liệu: [nhiều vùng](../benchmarks/2026-12-24-multi-region.md)

## Bối cảnh

Người mua ở hai châu lục, và một vùng (cả trung tâm dữ liệu) có thể mất. Hai điều cần đạt: xem vé nhanh ở bất cứ đâu, và mất một vùng thì vẫn bán tiếp mà **không khách nào trả tiền
rồi mất vé**.

Cái khó là kho vé. Mỗi khu vé đứng là một dòng trong Postgres, và mỗi lượt bán giữ khoá dòng đó tới lúc COMMIT xong (ADR-0006). Hai vùng cách nhau khoảng 180 ms một vòng mạng. Nếu
COMMIT phải chờ vùng kia xác nhận thì mỗi giây chỉ còn bán được vài lượt.

## Quyết định

### Chia theo suất diễn

1. **Mỗi suất diễn thuộc đúng một *cụm*.** Một cụm là một bản đầy đủ của hệ thống với database riêng. Cụm có một vùng chủ, nơi nhận mọi thao tác ghi, và một bản sao ở vùng kia (sao chép
   vật lý của Postgres). Không bao giờ có hai nơi cùng bán một dòng kho.
2. **ID tự nói nó thuộc cụm nào.** Số: `cụm × 10^12 + n`. UUID: version 8 với số cụm ngay sau version, `xxxxxxxx-xxxx-8CCx-…`. Cửa vào (nginx) chỉ nhìn URL là biết gửi đi đâu, không phải tra
   bảng nào. Request không có ID thì chọn bằng `?cell=`, không chọn thì là cụm của vùng đó.
3. **Đọc công khai ở bản sao tại chỗ**: sự kiện, sơ đồ ghế, số vé còn, giá, chợ bán lại. Chúng vốn đã được phép trễ một giây. Hold và đơn của khách luôn hỏi vùng chủ, để họ thấy ngay việc
   mình vừa làm.
4. `ticketing.region.cell=0` (mặc định) là một vùng, và không có gì thay đổi.

### Chỉ chờ vùng kia trước việc không rút lại được

5. **Mọi COMMIT mặc định không chờ** (`synchronous_commit = local`). Mất vùng chủ thì mất vài giao dịch cuối: hold và đơn chưa trả tiền. Khách phải giữ vé lại.
6. **Chờ vùng kia có dữ liệu** (`region/Standby`) trước đúng bốn việc:

   | Trước khi | Nếu không chờ |
   |---|---|
   | đưa khách sang trang thanh toán | khách trả tiền cho một đơn không còn tồn tại |
   | cho khách thấy mã QR (phát vé, đổi chủ vé) | mã đã in ra không vào được cổng |
   | hoàn tiền | vùng mới vừa phát vé, vùng cũ lại hoàn tiền |
   | trả tiền người bán lại | trả hai lần, hoặc trả cho một lượt bán không còn |

   Không việc nào trong số này giữ khoá dòng kho. Nhiều khách cùng chờ thì dùng chung một lượt, nên chỉ tốn một kết nối database.
7. **Nhận webhook thì không cần chờ.** Mất kết quả thanh toán thì vùng mới tự hỏi lại cổng thanh toán (ADR-0011).
8. **Chính việc chờ này chặn vùng chủ cũ.** Mạng đứt mà cả hai vùng còn sống thì vùng cũ vẫn tưởng mình là chủ. Nhưng không ai xác nhận cho nó, nên nó không nhận tiền, không phát vé, không hoàn
   tiền được. Việc duy nhất nó làm được là giữ vé, và các hold đó sẽ mất.

### Chuyển vùng

9. **Người trực ra lệnh** (`scripts/region.sh`), không tự động. Chỉ có hai vùng thì mỗi bên không phân biệt được "bên kia chết" với "mạng đứt". Tự động thì cần một bên thứ ba ở vùng khác nữa.
   - `failover`: bản sao lên làm chủ.
   - `alone`: vùng phụ chết, cho vùng chủ nhận tiền mà không cần bản sao.
   - `rejoin`: xoá dữ liệu của vùng đã mất quyền, chép lại từ đầu.
10. **App tự đổi vai theo database** (`pg_is_in_recovery()`, hỏi mỗi 500 ms), không cần khởi động lại. Ở bản sao thì job không chạy và mọi thao tác ghi nhận 503 `read-only-region`.
11. Vùng mới lên thay bỏ qua 1.000 ID kiểu số, để ID mà vùng cũ đã đưa cho khách không bị dùng lại cho thứ khác.
12. **Ai là chủ thật thì so timeline của Postgres**, không hỏi cửa vào. Bản đầu của script hỏi cửa vào, và trong một lần thử mạng đứt nó đã xoá nhầm vùng mới, mất cả đơn đã trả tiền.

### Khi quá đông

13. **Cửa vào từ chối bớt đám đông** (2026-12-31, [đo](../benchmarks/2026-12-31-region-crowd.md)): mỗi app chỉ nhận 200 request của họ cùng lúc (`EDGE_CROWD_LIMIT`), quá thì `503 too-busy`. Không có nó thì 2.000 người cùng giữ vé làm app chết.
    Người đã giữ được vé không bị đếm ở đây; app tự giới hạn nhóm này ở 300. Request chuyển sang vùng kia do cửa vào bên đó đếm.
    Không để app từ chối đám đông như ở bản một vùng (ADR-0016 mục 12): cửa vào coi 503 của app là vùng hỏng và dồn người xem sang vùng kia. Cách chia nhóm phải giống `InFlightLimit`, `InFlightLimitTests` so hai nơi.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Chờ vùng kia ở mọi COMMIT | Một dòng kho còn ~5 vé/giây thay vì ~540. Chia 16 bucket (ADR-0007) cũng chỉ ~50 |
| Không chờ gì cả | Đo được 26 khách mất trắng khi vùng chết, 119 khi mạng đứt |
| Hai vùng cùng ghi, tự hoà giải sau | Hai nơi cùng bán chiếc vé cuối. Không hoà giải được một chỗ ngồi có hai người |
| Chia sẵn kho cho mỗi vùng | Vùng này hết vé trong khi vùng kia còn, và giới hạn vé mỗi người phải đếm ở cả hai nơi |
| CockroachDB, Spanner | Mỗi lần ghi vẫn phải hỏi vùng khác, dòng nóng vẫn chậm như dòng đầu bảng. Và phải thay toàn bộ phần SQL đã đo |
| Bảng tra "suất diễn này ở cụm nào" | Thêm một thứ phải có mặt ở mọi vùng và không được sai. ID đã nói sẵn |

## Hệ quả

- **Vùng phụ chết thì vùng chủ cũng ngừng nhận tiền** cho tới khi người trực gõ `alone`. Đây là cái giá của mục 6: giữ vé vẫn chạy, nhưng khách không trả tiền được.
  Gõ `alone` khi vùng kia thật ra còn sống và đã lên thay thì mất hết bảo vệ ở mục 8.
- Khách ở xa vùng chủ thấy trang nhanh nhưng mỗi thao tác mua vẫn tốn một vòng mạng. Với flash sale, họ thiệt hơn người ở gần; phòng chờ bốc thăm (ADR-0014) làm việc đó công bằng lại.
- Hold và đơn chưa trả tiền trong khoảng trễ cuối cùng bị mất khi chuyển vùng. Khách nhận 404 và phải mua lại, có thể không còn vé.
- Bắt đầu trả tiền chậm thêm khoảng 250–280 ms cho mọi khách, kể cả khách ở gần.
- **Kiểm tra invariant trong database không phát hiện được dữ liệu đã mất.** Sau mỗi lần chuyển vùng phải đối chiếu với sao kê của cổng thanh toán
  ([ADR-0025](0025-gateway-statement.md)): `POST /api/admin/statement-checks`.
- Ngay sau `rejoin` có khoảng một giây không nhận tiền, trong lúc Postgres và app nhận ra bản sao mới. Client gửi lại là được.
- **Tài khoản và voucher thuộc về từng cụm.** Token dùng được ở mọi cụm (chung `JWT_SECRET`), nhưng đăng nhập phải tới đúng cụm đã đăng ký. Hệ thống thật nên để tài khoản ở một dịch vụ
  toàn cầu. Email của khách thuộc cụm khác được hỏi ở bản sao tại chỗ.
- **Hàng đợi phòng chờ nằm ở Redis của từng vùng** và mất khi chuyển vùng: khách phải xếp hàng lại.
- Lượt soát vé ở cổng không chờ vùng kia. Mất vùng đúng giờ mở cổng thì vài lượt vào cuối có thể mất, và mã đó vào lại được một lần. Máy soát còn giữ nhật ký riêng (ADR-0018).
- Chỉ chạy với kho nằm trong Postgres và bản monolith. v3 (kho ở Redis) và bản tách service (lệnh ở Kafka) bị từ chối lúc khởi động khi `cell > 0`, vì Redis và Kafka không được sao chép
  sang vùng kia. Dashboard cho ban tổ chức cũng chưa có ở chế độ này.
- Giao dịch phát vé đang chờ xác nhận mà Postgres của vùng bị cô lập khởi động lại thì Postgres coi nó là đã commit: vùng cũ có thể đưa ra một mã QR mà vùng mới không có. Hiếm, và chưa chặn.
- Chuyển vùng có kế hoạch (`PLANNED=1`) dừng vùng cũ rồi chờ bản sao nhận hết, nên không mất gì.

## Kiểm chứng

- `RegionFlowTests`: hai Postgres sao chép thật, một app ở mỗi bên, bên kia im lặng, rồi chủ chết hẳn.
- `EdgeRoutingTests`: nginx với đúng file cấu hình của cửa vào.
- `scripts/bench-regions.sh`.
