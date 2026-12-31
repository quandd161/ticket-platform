-- Message rời transaction rồi mới được gửi ở luồng khác: nhớ request nào sinh ra nó, để vết của request nối liền qua Kafka (ADR-0029). NULL khi không theo vết.
ALTER TABLE outbox_event ADD COLUMN traceparent TEXT;
