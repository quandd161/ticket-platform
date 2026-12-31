# ADR-0018: Vé QR và soát vé, kể cả khi mất mạng

- Trạng thái: Accepted — 2026-12-23
- Liên quan: [ADR-0010](0010-order-state-machine.md), [ADR-0016](0016-split-services.md)

## Bối cảnh

Đơn đã trả tiền phải thành vé vào cửa. Cổng sân vận động hay mất mạng, mà không thể bắt 40.000 người đứng chờ mạng.

## Quyết định

### Phát vé

1. **Bảng `orders` là hàng đợi.** Job lấy đơn `PAID` (`FOR UPDATE SKIP LOCKED`), ghi vé, ghi email xác nhận và chuyển đơn sang `TICKET_ISSUED` trong một
   transaction. App chết lúc nào thì đơn vẫn `PAID` và được làm lại. Không cần Kafka, nên monolith và bản tách service chạy như nhau.
2. **Một đơn hỏng không chặn các đơn khác**: lô lỗi thì làm từng đơn, đơn lỗi bị bỏ qua, ghi log và đếm ở metric `ticketing.tickets.broken-orders`.
3. **QR là dữ liệu có chữ ký Ed25519**: id vé, suất diễn, khu giá, ghế. Dài 146 ký tự.

### Soát vé

4. **Máy quét chỉ giữ khoá công khai** và danh sách vé bị thu hồi hoặc đã dùng (`GET /api/gate/performances/{id}/bundle`), nên kiểm tra được vé khi mất mạng.
5. **Một API cho cả hai trường hợp**: quét online gửi lô một lượt, máy vừa có mạng lại gửi lô tới 500 lượt.
6. **Idempotent theo `scanId`** do máy quét sinh. Mất câu trả lời thì gửi lại và vẫn nhận `ACCEPTED`, không bị báo nhầm là vé đã dùng.
7. **Vé offline trùng thì không từ chối được nữa, vì người đã vào.** Server ghi thành sự cố (`gate_incident`) để ban tổ chức xử lý.
8. **Tài khoản riêng cho máy quét** (role `GATE`): mất máy quét không mất quyền admin. Gắn máy với một ban tổ chức thì nó chỉ quét được vé của ban đó (ADR-0031), và ban tự thêm được máy (ADR-0033). Người soát dùng trang web trên điện thoại (ADR-0034).

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Chữ ký HMAC | Máy quét phải giữ khoá bí mật: mất một máy là in được vé giả |
| QR chỉ chứa id, máy quét tải sẵn danh sách vé | Phải tải lại liên tục; vé bán sát giờ chưa có trong máy |
| Mất mạng thì không cho vào | An toàn nhất, nhưng tắc cổng |
| Phát vé qua Kafka (`order.paid`) | Thêm một đường đi có thể mất hoặc trùng, trong khi trạng thái đơn đã đủ để biết ai chưa có vé |

## Hệ quả

- **Ảnh chụp QR vào được hai lần nếu có ít nhất một máy offline.** Chỉ phát hiện được sau khi đồng bộ. Máy quét tải sẵn vé đã dùng ở cổng khác mỗi 5 giây (ADR-0034 mục 10),
  nên chỉ còn lọt những vé vào ở cổng khác sau lúc máy đó mất mạng.
- Máy offline không biết vé vừa bị thu hồi cho tới khi tải lại bundle.
- Giờ quét offline lấy theo đồng hồ của máy quét, chỉ để tham khảo.
- **Chạy thật phải đặt** `TICKET_PRIVATE_KEY`, `TICKET_PUBLIC_KEY`: khoá mặc định nằm trong repo. Đổi khoá thì đưa khoá công khai cũ vào `retired-public-keys`.
- Ed25519 của JDK tốn ~0,5 ms CPU mỗi lần ký hoặc kiểm tra. Job phát vé ký tuần tự, nên được ~1.400 vé/giây.
- Mỗi vé vào cửa một lần, không có ra rồi vào lại. Chưa có hoàn vé sau khi đã phát.
- Lần đầu chạy bản này, job phát vé cho cả các đơn `PAID` cũ trong DB dev.

## Kiểm chứng

- `TicketFlowTests`: nhiều instance cùng phát vé; 20 máy quét cùng một vé; gửi lại; lô offline chen nhau; kiểm tra vé chỉ bằng khoá công khai; đọc lại ảnh QR.
- `TicketSignerTests`: đổi một byte bất kỳ thì vé hỏng.
- `scripts/bench-after-sale.sh` (`PART=gate`): 40.000 vé, 40 máy quét, 10% offline ([báo cáo](../benchmarks/2026-12-23-p6-after-sale.md)).
