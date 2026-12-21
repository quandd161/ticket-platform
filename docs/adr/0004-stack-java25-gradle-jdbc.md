# ADR-0004: Java 25, Gradle Kotlin DSL, JdbcClient thay vì JPA

- Trạng thái: Accepted — 2026-12-21

## Quyết định

| Hạng mục | Chọn | Lý do |
|---|---|---|
| Java | **25 (LTS)** thay vì 21 như HANDOFF | Có sẵn trên máy; virtual threads không còn bị pin trong `synchronized` (JEP 491) — ít bẫy khi đo |
| Framework | Spring Boot 4.2, Spring Modulith 2.2 | Bản mới nhất tại thời điểm tạo repo |
| Build | Gradle Kotlin DSL + wrapper | User quen Gradle |
| Truy cập DB | `JdbcClient` + SQL viết tay | Bài học chính là *câu SQL nào* chạy (FOR UPDATE, conditional UPDATE, SKIP LOCKED). JPA che mất điều đó và thêm biến số (dirty checking, flush) khi benchmark |
| Migration | Flyway | Chuẩn, đơn giản |
| Thread model | Virtual threads (`spring.threads.virtual.enabled=true`) | Thực tế với I/O-bound; lưu ý pool DB trở thành nút cổ chai thật — cần đo |
| UI | Không có ở P1 | Trọng tâm API + k6; thử bằng `http/*.http` |
| Auth P1 | Header `X-User-Id` | Identity làm ở P4 |

## Hệ quả

- Viết nhiều SQL hơn; đổi lại mỗi chiến lược P2 là một class nhỏ, dễ so sánh.
- Với virtual threads, số request đồng thời không bị giới hạn bởi Tomcat thread pool mà bởi
  HikariCP `maximum-pool-size` → phải đặt và ghi lại giá trị này trong mọi benchmark.
