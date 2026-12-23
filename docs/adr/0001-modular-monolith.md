# ADR-0001: Modular monolith với Spring Modulith

- Trạng thái: Accepted — 2026-12-21. Từ P5 chạy tách service được, xem ADR-0016

## Bối cảnh

Dự án có 12 bounded context (HANDOFF §4) nhưng một người làm. Mục tiêu học: thấy *vì sao*
và *khi nào* cần tách service, không phải bắt đầu bằng microservices rồi trả giá vận hành
từ ngày đầu. Phần nóng (inventory, waiting room) có tải khác hẳn phần còn lại (catalog, organizer).

## Quyết định

- Một Spring Boot app, mỗi bounded context là một package top-level dưới `com.ticketing`
  (`catalog`, `campaign`, `inventory`, `order`, `payment`, `shared`, ...).
- Spring Modulith kiểm tra ranh giới trong test (`ApplicationModules.verify()`): module khác
  chỉ được dùng các type public ở package gốc của module; `internal` sub-package là riêng tư.
- Mỗi module sở hữu bảng của mình (xem `docs/design/01-data-model.md`), không ghi bảng module khác.
- Giao tiếp chéo module: gọi method đồng bộ khi cần cùng transaction (P1), chuyển dần sang
  application event (Spring Modulith event publication registry = outbox) cho các bước có thể
  bất đồng bộ (cấp vé, notification).
- Tách service ở P5 cho `inventory` và `waiting-room`, có số liệu chứng minh (ví dụ: tài nguyên
  bị chiếm bởi inventory làm chậm catalog, cần scale độc lập).

## Phương án đã cân nhắc

| Phương án | Lý do không chọn bây giờ |
|---|---|
| Microservices từ đầu | Chi phí vận hành (deploy, tracing, saga) lớn trước khi có bài toán thật; khó benchmark từng biến |
| Monolith không ranh giới | Khi tách ở P5 sẽ phải gỡ rối phụ thuộc; mất bài học thiết kế module |
| Multi-module Gradle | Ranh giới cứng hơn nhưng nặng thủ tục; Modulith cho phép kiểm tra bằng test, đủ cho giai đoạn này. Có thể chuyển sau. |

## Hệ quả

- (+) Một transaction DB cho luồng hold → order trong P1: đơn giản, đúng.
- (+) Benchmark từng thay đổi trên một process, ít nhiễu.
- (−) Phải tự giữ kỷ luật không JOIN/FK chéo vào bảng nóng (để P5 tách được).
- (−) Một tiến trình: lỗi OOM ở module này làm sập cả app — chấp nhận ở P1–P4.

## Kiểm chứng

- Test `ModularityTests` chạy trong CI/`./gradlew test`.
- Trước P5: đo tài nguyên theo module (metrics có tag `module`) để có dữ liệu cho quyết định tách.
