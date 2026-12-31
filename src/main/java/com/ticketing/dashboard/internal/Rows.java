package com.ticketing.dashboard.internal;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import tools.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy;
import tools.jackson.databind.annotation.JsonNaming;

/** Các dòng Debezium gửi tới, chỉ gồm cột cần dùng. Danh sách cột cho phép ra khỏi DB nằm ở infra/debezium/connector.json. */
final class Rows {

    private Rows() {
    }

    @JsonNaming(SnakeCaseStrategy.class)
    record Order(long performanceId, String status, long totalAmount, long discountAmount, Long refundedAmount, Instant paidAt) {

        /** Tiền còn giữ, sau khi trừ các vé đã trả lại. {@code refundedAmount} null: dòng ghi vào Kafka trước khi có cột này. */
        long revenue() {
            return totalAmount - (refundedAmount == null ? 0 : refundedAmount);
        }

        boolean counted() {
            return paidAt != null && (status.equals("PAID") || status.equals("TICKET_ISSUED"));
        }

        Instant paidMinute() {
            return paidAt.truncatedTo(ChronoUnit.MINUTES);
        }
    }

    @JsonNaming(SnakeCaseStrategy.class)
    record Ticket(long performanceId, long priceZoneId, String status) {

        /** Vé đã đổi chủ có một vé khác thay chỗ, đếm cả hai là thừa. */
        boolean counted() {
            return !status.equals("REISSUED");
        }
    }

    @JsonNaming(SnakeCaseStrategy.class)
    record Performance(long id, long eventId, long venueId, Instant startsAt) {
    }

    /** @param organizerId null: chưa giao cho ai, hoặc dòng ghi vào Kafka trước khi có cột này */
    @JsonNaming(SnakeCaseStrategy.class)
    record Event(String name, Long organizerId) {
    }

    record Venue(String name) {
    }

    record PriceZone(String name, long price) {
    }

    record Heartbeat(Instant at) {
    }
}
