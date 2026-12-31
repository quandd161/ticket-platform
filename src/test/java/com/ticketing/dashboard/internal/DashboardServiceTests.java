package com.ticketing.dashboard.internal;

import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.kafka.config.TopicBuilder;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.redpanda.RedpandaContainer;

import com.ticketing.RedisKafkaContainers;
import com.ticketing.identity.OrganizerLookup;
import com.ticketing.identity.OrganizerScope;

/** Service dashboard thật với Kafka thật. Test tự gửi message thay Debezium; đường đi từ Postgres được kiểm tra ở scripts/bench-dashboard.sh. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dashboard")
@TestPropertySource(properties = { "ticketing.kafka.topic-prefix=x.", "spring.kafka.streams.application-id=x.dashboard" })
@SuppressWarnings({ "rawtypes", "unchecked" })
class DashboardServiceTests {

    @TestConfiguration(proxyBeanMethods = false)
    static class Kafka {
        @Bean
        @ServiceConnection
        RedpandaContainer redpanda() {
            return RedisKafkaContainers.newRedpanda();
        }
    }

    /** Bảng của lần chạy trước không khớp với Kafka mới */
    @TempDir
    static Path state;

    @DynamicPropertySource
    static void state(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.streams.state-dir", state::toString);
    }

    @LocalServerPort
    int port;
    @Autowired
    RedpandaContainer redpanda;
    @Autowired
    ApplicationContext context;
    @Autowired
    DashboardController controller;

    private ResponseEntity<Map> get(String path) {
        return RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (q, r) -> { }).build()
                .get().uri(path).retrieve().toEntity(Map.class);
    }

    private KafkaProducer<String, String> producer() {
        return new KafkaProducer<>(Map.<String, Object>of("bootstrap.servers", redpanda.getBootstrapServers()), new StringSerializer(), new StringSerializer());
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(40));
        while (!condition.getAsBoolean()) {
            assertThat(Instant.now()).as(what).isBefore(deadline);
            Thread.sleep(100);
        }
    }

    @Test
    void readsChangesFromKafkaAndAnswersWithoutADatabase() throws Exception {
        assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
        await("loaded", () -> get("/api/admin/dashboard/performances").getStatusCode().value() == 200);

        Instant minute = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        try (var producer = producer()) {
            for (var row : List.of(
                    List.of("venue", "{\"id\":3}", "{\"id\":3,\"name\":\"Mỹ Đình\"}"),
                    List.of("event", "{\"id\":2}", "{\"id\":2,\"name\":\"Concert\",\"organizer_id\":5}"),
                    List.of("performance", "{\"id\":7}", "{\"id\":7,\"event_id\":2,\"venue_id\":3,\"starts_at\":\"2026-12-30T12:00:00Z\"}"),
                    List.of("price_zone", "{\"id\":9}", "{\"id\":9,\"name\":\"VIP\",\"price\":4000}"),
                    List.of("cdc_heartbeat", "{\"id\":1}", "{\"id\":1,\"at\":\"%s\"}".formatted(minute)))) {
                producer.send(new ProducerRecord<>("x.cdc.public." + row.get(0), row.get(1), row.get(2)));
            }
            for (int i = 0; i < 300; i++) {
                String id = UUID.randomUUID().toString();
                String key = "{\"id\":\"" + id + "\"}";
                String order = "{\"performance_id\":7,\"status\":\"%s\",\"total_amount\":4000,\"discount_amount\":0,\"paid_at\":%s}";
                producer.send(new ProducerRecord<>("x.cdc.public.orders", key, order.formatted("RESERVED", "null")));
                producer.send(new ProducerRecord<>("x.cdc.public.orders", key, order.formatted("PAID", "\"" + minute + "\"")));
                producer.send(new ProducerRecord<>("x.cdc.public.ticket", key,
                        "{\"performance_id\":7,\"price_zone_id\":9,\"status\":\"%s\"}".formatted(i < 100 ? "CHECKED_IN" : "ISSUED")));
            }
        }
        await("all counted", () -> get("/api/admin/dashboard/performances/7").getBody().get("summary") instanceof Map s
                && s.get("orders").equals(300) && s.get("ticketsIssued").equals(300));

        Map detail = get("/api/admin/dashboard/performances/7").getBody();
        assertThat((Map) detail.get("summary")).containsEntry("event", "Concert").containsEntry("venue", "Mỹ Đình")
                .containsEntry("revenue", 1_200_000).containsEntry("checkedIn", 100);
        assertThat((List<Map>) detail.get("zones")).singleElement().satisfies(z -> assertThat(z).containsEntry("name", "VIP").containsEntry("issued", 300));
        assertThat((List<Map>) detail.get("minutes")).singleElement().satisfies(m -> assertThat(m).containsEntry("orders", 300));
        assertThat(Instant.parse((String) detail.get("sourceAliveAt"))).isEqualTo(minute);
        assertThat(get("/api/admin/dashboard/performances/8").getStatusCode().value()).isEqualTo(404);

        assertThat(controller.overview(OrganizerScope.EVERYTHING).performances()).hasSize(1);
        assertThat(controller.overview(OrganizerScope.of(5, () -> controller)).performances()).hasSize(1);
        assertThat(controller.overview(OrganizerScope.of(6, () -> controller)).performances()).isEmpty();
        assertThat(controller.organizerOf(OrganizerLookup.Kind.PERFORMANCE, 8)).isEmpty();

        // Không compact thì Kafka xoá đơn cũ sau vài ngày, và dựng lại dashboard sẽ ra số thiếu
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", redpanda.getBootstrapServers()))) {
            for (String topic : List.of("x.cdc.public.orders", "x.cdc.public.ticket", "x.dashboard.performances", "x.dashboard.minutes")) {
                var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
                assertThat(admin.describeConfigs(List.of(resource)).all().get().get(resource).get("cleanup.policy").value()).as(topic).isEqualTo("compact");
            }
            // Topic bị tạo lại: bảng tại chỗ không còn khớp và Streams dừng hẳn
            String heartbeat = "x.cdc.public.cdc_heartbeat";
            admin.deleteTopics(List.of(heartbeat)).all().get();
            await("topic deleted", () -> !admin.listTopics().names().toCompletionStage().toCompletableFuture().join().contains(heartbeat));
            admin.createTopics(List.of(TopicBuilder.name(heartbeat).partitions(1).replicas(1).compact().build())).all().get();
        }
        await("working again", () -> { // sau lần dừng, chỉ còn nhịp mới
            try (var producer = producer()) {
                producer.send(new ProducerRecord<>("x.cdc.public.cdc_heartbeat", "{\"id\":1}", "{\"id\":1,\"at\":\"2026-12-30T00:00:00Z\"}"));
            }
            var body = get("/api/admin/dashboard/performances/7");
            assertThat(body.getStatusCode().value()).isIn(200, 503); // nói rõ là đang nạp, không phải lỗi 500
            return body.getStatusCode().value() == 200 && "2026-12-30T00:00:00Z".equals(body.getBody().get("sourceAliveAt"))
                    && ((Map) body.getBody().get("summary")).get("orders").equals(300);
        });
    }
}
