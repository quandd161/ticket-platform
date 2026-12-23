/**
 * Dashboard cho ban tổ chức (ADR-0020): bên đọc của CQRS. Nhận thay đổi của core qua CDC, cộng dồn bằng Kafka Streams, trả lời từ bộ nhớ tại chỗ.
 * Chạy thành service riêng ở mọi cách triển khai, không nối Postgres và không gọi module nào khác.
 */
package com.ticketing.dashboard;
