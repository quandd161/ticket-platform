# ADR-0029: Theo vết request (tracing)

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0016](0016-split-services.md)

## Bối cảnh

Khi tách service, một lần trả tiền đi qua cổng, `core`, Kafka, `inventory`, rồi về lại `core`. Prometheus cho biết cái gì chậm, nhưng không cho biết **một** đơn cụ thể
đã mất thời gian ở đâu. Trước đây phải ghép log của ba service bằng tay.

## Quyết định

1. **OpenTelemetry qua Micrometer**, gửi thẳng từ app tới Jaeger (`docker compose --profile tracing up -d jaeger`). Vết gồm request vào, HTTP gọi đi, từng câu SQL, lệnh Redis
   và message Kafka của saga.
2. **Mặc định tắt** (`TRACING_ENABLED`). Chi phí chưa đo, nên không để nó lẫn vào các benchmark.
3. **Chỉ request mới mở được một vết.** Các job nền chạy vài chục lần mỗi giây; để chúng tự mở vết thì vết của khách chìm trong đó. Prometheus và healthcheck cũng bị bỏ qua.
4. **Việc ghi vào outbox cất kèm `traceparent`** (`outbox_event.traceparent`). Job gửi outbox chạy sau, ở luồng khác; nó đọc cột này để nối tiếp đúng vết của request
   đã tạo ra việc (`TraceLink`). Request không được theo vết thì cột là NULL.
5. **URL gọi đi dùng tham số mẫu** (`/holds/{id}`), không cộng chuỗi, để tên span không khác nhau theo từng id.
6. **Vết ghi câu SQL, không ghi giá trị tham số**: email, mã xác minh và mã QR không ra khỏi database.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Java agent của OpenTelemetry | Không phải sửa code, nhưng thêm RAM cho mỗi JVM, và không biết outbox là một chỗ cần nối |
| OpenTelemetry Collector đứng giữa | Cần khi có nhiều đích hoặc lấy mẫu theo kết quả; ở đây thêm một thứ phải nuôi |
| Chỉ gắn mã request vào log | Rẻ hơn, nhưng không thấy được việc nào lồng trong việc nào và mỗi việc mất bao lâu |
| Xem vết trong Grafana | Datasource Jaeger của Grafana 13.4 gọi API mà Jaeger 2.23 đã bỏ (404). Jaeger có trang riêng |

## Hệ quả

- **Ba chỗ vết bị đứt**: event kho của v3 (Redis → Kafka → Postgres), việc do job tự tìm ra (phát vé, gửi thư), và webhook của cổng giả lập, vốn mở một vết mới.
- Client gửi sẵn header `traceparent` thì app theo quyết định của họ, tức người ngoài ép được app ghi vết. Gateway và cửa vào của bản nhiều vùng vì thế bỏ header này; monolith đứng một mình thì vẫn nhận.
- Jaeger giữ vết trong RAM, khởi động lại là mất. Đủ cho dev.
- Mỗi hàng outbox to thêm 55 byte khi bật.

## Kiểm chứng

- `PostgresSplitFlowTests.oneTraceFollowsThePaymentThroughKafka`: từ webhook ở `core` tới câu `UPDATE hold` ở `inventory` cùng một trace id.
- Chạy app thật với Jaeger rồi mua vé qua trình duyệt: giữ một ghế là 8 span (1 script Redis, 6 câu SQL, 1 request); 400 vết không chứa email nào.
