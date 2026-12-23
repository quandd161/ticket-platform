/**
 * Nối các service lại với nhau khi chạy tách rời (ADR-0016): client HTTP, API nội bộ {@code /internal/**}, outbox và các bước saga qua
 * Kafka. Package con là service mà phần đó chạy ở trong. Monolith không nạp gì ở đây, và không module nào phụ thuộc vào module này.
 */
package com.ticketing.remote;
