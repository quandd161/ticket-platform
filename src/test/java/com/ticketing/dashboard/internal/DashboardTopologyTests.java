package com.ticketing.dashboard.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import java.util.stream.IntStream;

import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.TopologyTestDriver;
import org.apache.kafka.streams.errors.LogAndContinueExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ticketing.dashboard.internal.Totals.Sales;
import com.ticketing.dashboard.internal.Totals.Tickets.Zone;
import com.ticketing.shared.Topics;

import tools.jackson.databind.json.JsonMapper;

/** Topology với message đúng dạng Debezium gửi, không cần Kafka. */
class DashboardTopologyTests {

    private static final String ORDERS = "cdc.public.orders";
    private static final String TICKETS = "cdc.public.ticket";

    @TempDir
    Path state;
    TopologyTestDriver driver;

    @BeforeEach
    void start() {
        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, "test");
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "unused:1");
        props.put(StreamsConfig.STATE_DIR_CONFIG, state.toString());
        props.put(StreamsConfig.TOPOLOGY_OPTIMIZATION_CONFIG, StreamsConfig.OPTIMIZE);
        props.put(StreamsConfig.DESERIALIZATION_EXCEPTION_HANDLER_CLASS_CONFIG, LogAndContinueExceptionHandler.class);
        StreamsBuilder builder = new StreamsBuilder();
        new DashboardTopology(new Topics("t."), JsonMapper.builder().build()).build(builder);
        driver = new TopologyTestDriver(builder.build(props), props);
    }

    @AfterEach
    void stop() {
        driver.close();
    }

    private void send(String topic, String key, String value) {
        driver.createInputTopic("t." + topic, new StringSerializer(), new StringSerializer()).pipeInput(key, value);
    }

    private void order(String id, String status, long total, long discount, String paidAt) {
        send(ORDERS, "{\"id\":\"" + id + "\"}", orderRow(id, status, total, discount, paidAt));
    }

    private static String orderRow(String id, String status, long total, long discount, String paidAt) {
        return """
                {"id":"%s","performance_id":7,"status":"%s","total_amount":%d,"discount_amount":%d,"paid_at":%s,"__deleted":"false"}"""
                .formatted(id, status, total, discount, paidAt == null ? "null" : "\"" + paidAt + "\"");
    }

    private void ticket(String id, long zone, String status) {
        send(TICKETS, "{\"id\":\"" + id + "\"}", "{\"id\":\"%s\",\"performance_id\":7,\"price_zone_id\":%d,\"status\":\"%s\"}".formatted(id, zone, status));
    }

    private Totals totals() {
        return (Totals) driver.getKeyValueStore(DashboardTopology.PERFORMANCES).get("7");
    }

    private Object minute(String minute) {
        return driver.getKeyValueStore(DashboardTopology.MINUTES).get("7|" + minute);
    }

    @Test
    void countsOnlyPaidOrdersAndEachOneOnce() {
        order("a", "RESERVED", 900, 100, null);
        assertThat(totals()).isNull();
        order("a", "PAID", 900, 100, "2026-12-23T10:05:59.999999Z");
        order("a", "PAID", 900, 100, "2026-12-23T10:05:59.999999Z"); // Debezium gửi lại sau khi khởi động lại
        order("a", "TICKET_ISSUED", 900, 100, "2026-12-23T10:05:59.999999Z");
        order("b", "PAID", 500, 0, "2026-12-23T10:06:00Z");
        order("c", "CANCELLED", 500, 0, null);
        assertThat(totals().sales()).isEqualTo(new Sales(2, 1400, 100));
        assertThat(minute("2026-12-23T10:05:00Z")).isEqualTo(new Sales(1, 900, 100));
        assertThat(minute("2026-12-23T10:06:00Z")).isEqualTo(new Sales(1, 500, 0));
    }

    @Test
    void refundsAndDeletedRowsAreTakenOut() {
        order("a", "PAID", 900, 0, "2026-12-23T10:05:00Z");
        order("b", "PAID", 500, 0, "2026-12-23T10:05:00Z");
        order("a", "REFUNDED", 900, 0, "2026-12-23T10:05:00Z");
        assertThat(totals().sales()).isEqualTo(new Sales(1, 500, 0));
        send(ORDERS, "{\"id\":\"b\"}", null);
        assertThat(totals().sales()).isEqualTo(Sales.NONE);
        assertThat(minute("2026-12-23T10:05:00Z")).isEqualTo(Sales.NONE);
    }

    /** Vé trả lại thì trừ khỏi doanh thu; đơn vẫn tính là một đơn, và phút bán cũng được sửa. */
    @Test
    void returnedTicketsAreTakenOutOfTheRevenue() {
        String at = "2026-12-23T10:05:00Z";
        order("a", "TICKET_ISSUED", 900, 100, at); // dòng ghi trước khi có cột refunded_amount
        for (int refunded : new int[] { 300, 600, 600 }) {
            send(ORDERS, "{\"id\":\"a\"}", orderRow("a", "TICKET_ISSUED", 900, 100, at).replace("\"paid_at\"", "\"refunded_amount\":" + refunded + ",\"paid_at\""));
        }
        assertThat(totals().sales()).isEqualTo(new Sales(1, 300, 100));
        assertThat(minute(at)).isEqualTo(new Sales(1, 300, 100));
        send(ORDERS, "{\"id\":\"a\"}", orderRow("a", "REFUNDED", 900, 100, at).replace("\"paid_at\"", "\"refunded_amount\":600,\"paid_at\""));
        assertThat(totals().sales()).isEqualTo(Sales.NONE);
    }

    @Test
    void ticketsMoveBetweenStatesWithinTheirZone() {
        ticket("t1", 1, "ISSUED");
        ticket("t2", 1, "ISSUED");
        ticket("t3", 2, "ISSUED");
        ticket("t1", 1, "CHECKED_IN");
        ticket("t1", 1, "CHECKED_IN");
        ticket("t3", 2, "VOID");
        ticket("t2", 1, "REISSUED"); // bán lại: t4 thay chỗ t2
        ticket("t4", 1, "ISSUED");
        assertThat(totals().tickets().zones()).isEqualTo(Map.of(1L, new Zone(2, 1, 0), 2L, new Zone(1, 0, 1)));
        assertThat(totals().sales()).isEqualTo(Sales.NONE);
    }

    /** Connector chết và đọc lại từ một chỗ cũ hơn: các đơn đi lại các trạng thái đã qua, tổng cuối vẫn phải đúng. */
    @Test
    void replayingOldChangesEndsAtTheSameTotals() {
        List<Runnable> log = new ArrayList<>();
        Random random = new Random(1);
        long revenue = 0;
        for (int i : IntStream.range(0, 200).toArray()) {
            String id = UUID.randomUUID().toString();
            boolean refunded = random.nextInt(10) == 0;
            log.add(() -> order(id, "RESERVED", i, 0, null));
            log.add(() -> order(id, "PAID", i, 0, "2026-12-23T10:%02d:00Z".formatted(i % 60)));
            log.add(() -> order(id, refunded ? "REFUNDED" : "TICKET_ISSUED", i, 0, "2026-12-23T10:%02d:00Z".formatted(i % 60)));
            revenue += refunded ? 0 : i;
        }
        log.forEach(Runnable::run);
        Sales once = totals().sales();
        assertThat(once.revenue()).isEqualTo(revenue);
        log.subList(300, 600).forEach(Runnable::run);
        assertThat(totals().sales()).isEqualTo(once);
    }

    @Test
    void anUnreadableMessageIsSkipped() {
        send(ORDERS, "{\"id\":\"x\"}", "not json");
        order("a", "PAID", 900, 0, "2026-12-23T10:05:00Z");
        assertThat(totals().sales()).isEqualTo(new Sales(1, 900, 0));
    }
}
