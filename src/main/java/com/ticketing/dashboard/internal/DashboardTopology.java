package com.ticketing.dashboard.internal;

import java.time.Instant;
import java.util.List;

import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.common.utils.Bytes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Grouped;
import org.apache.kafka.streams.kstream.KTable;
import org.apache.kafka.streams.kstream.Materialized;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.state.KeyValueStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.ticketing.dashboard.internal.Totals.Sales;
import com.ticketing.dashboard.internal.Totals.Tickets;
import com.ticketing.shared.Topics;

import tools.jackson.databind.json.JsonMapper;

/**
 * Bảng của core → tổng theo suất diễn và theo phút.
 * <p>
 * Đọc topic CDC thành KTable (trạng thái mới nhất của từng dòng) chứ không phải KStream (từng sự kiện). Khi một dòng đổi, Streams trừ giá trị
 * cũ rồi cộng giá trị mới, nên Debezium gửi trùng không làm đếm hai lần, và đơn hoàn tiền tự bị trừ ra.
 * <p>
 * Kết quả ghi ra topic rồi đọc lại thành GlobalKTable: instance nào cũng có đủ số liệu, không phải hỏi nhau.
 */
@Component
class DashboardTopology {

    static final String CDC = "cdc.public.";
    /** Bảng lớn, chia nhiều partition để thêm instance được. */
    static final List<String> FACTS = List.of(CDC + "orders", CDC + "ticket");
    static final List<String> REFERENCES = List.of(CDC + "performance", CDC + "event", CDC + "venue", CDC + "price_zone", CDC + "cdc_heartbeat");
    static final List<String> VIEWS = List.of("dashboard.performances", "dashboard.minutes");

    static final String PERFORMANCES = "performances";
    static final String MINUTES = "minutes";

    private final Topics topics;
    private final JsonMapper json;

    DashboardTopology(Topics topics, JsonMapper json) {
        this.topics = topics;
        this.json = json;
    }

    @Autowired // builder do @EnableKafkaStreams tạo; Streams chỉ chạy sau khi mọi bean đã sẵn sàng
    void build(StreamsBuilder builder) {
        KTable<String, Rows.Order> paid = builder.table(topics.name(CDC + "orders"), rows(Rows.Order.class)).filter((id, o) -> o.counted());
        KTable<String, Sales> sales = paid.groupBy((id, o) -> KeyValue.pair(Long.toString(o.performanceId()), o), grouped("orders-by-performance", Rows.Order.class))
                .aggregate(() -> Sales.NONE, (key, o, s) -> s.add(o), (key, o, s) -> s.subtract(o), stored("sales", Sales.class));
        KTable<String, Tickets> tickets = builder.table(topics.name(CDC + "ticket"), rows(Rows.Ticket.class)).filter((id, t) -> t.counted())
                .groupBy((id, t) -> KeyValue.pair(Long.toString(t.performanceId()), t), grouped("tickets-by-performance", Rows.Ticket.class))
                .aggregate(() -> Tickets.NONE, (key, t, all) -> all.count(t, 1), (key, t, all) -> all.count(t, -1), stored("tickets", Tickets.class));
        sales.outerJoin(tickets, Totals::new).toStream()
                .to(topics.name("dashboard.performances"), Produced.with(Serdes.String(), serde(Totals.class)));
        paid.groupBy((id, o) -> KeyValue.pair(minuteKey(o.performanceId(), o.paidMinute()), o), grouped("orders-by-minute", Rows.Order.class))
                .aggregate(() -> Sales.NONE, (key, o, s) -> s.add(o), (key, o, s) -> s.subtract(o), stored("sales-by-minute", Sales.class))
                .toStream().to(topics.name("dashboard.minutes"), Produced.with(Serdes.String(), serde(Sales.class)));

        view(builder, "dashboard.performances", PERFORMANCES, Totals.class);
        view(builder, "dashboard.minutes", MINUTES, Sales.class);
        view(builder, CDC + "performance", "performance", Rows.Performance.class);
        view(builder, CDC + "event", "event", Rows.Event.class);
        view(builder, CDC + "venue", "venue", Rows.Venue.class);
        view(builder, CDC + "price_zone", "price_zone", Rows.PriceZone.class);
        view(builder, CDC + "cdc_heartbeat", "heartbeat", Rows.Heartbeat.class);
    }

    /** Giờ ISO luôn dài bằng nhau, nên thứ tự chữ cũng là thứ tự thời gian và đọc được một khoảng phút. */
    static String minuteKey(long performanceId, Instant minute) {
        return performanceId + "|" + minute;
    }

    /** Khoá của Debezium là JSON của khoá chính. */
    static String rowKey(long id) {
        return "{\"id\":" + id + "}";
    }

    private <T> void view(StreamsBuilder builder, String topic, String store, Class<T> type) {
        builder.globalTable(topics.name(topic), rows(type), stored(store, type));
    }

    private <T> Consumed<String, T> rows(Class<T> type) {
        return Consumed.with(Serdes.String(), serde(type));
    }

    /** Tên topic trung gian. Không đặt thì Streams đánh số theo thứ tự trong code, và sửa topology là lạc mất dữ liệu cũ. */
    private <T> Grouped<String, T> grouped(String name, Class<T> type) {
        return Grouped.with(name, Serdes.String(), serde(type));
    }

    private <T> Materialized<String, T, KeyValueStore<Bytes, byte[]>> stored(String name, Class<T> type) {
        return Materialized.<String, T, KeyValueStore<Bytes, byte[]>>as(name).withKeySerde(Serdes.String()).withValueSerde(serde(type));
    }

    <T> Serde<T> serde(Class<T> type) {
        return Serdes.serdeFrom((topic, value) -> value == null ? null : json.writeValueAsBytes(value),
                (topic, bytes) -> bytes == null ? null : json.readValue(bytes, type));
    }
}
