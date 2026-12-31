package com.ticketing.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;

/** Hàng đợi thông báo với nhà cung cấp giả lập, và các tin user đăng ký nhận. */
@TestPropertySource(properties = { "ticketing.notification.rate-per-second=100", "ticketing.notification.restock-interval=200ms",
        "ticketing.notification.restock-batch=2", "ticketing.notification.max-attempts=6", "ticketing.notification.lease=1s" })
@SuppressWarnings({ "rawtypes", "unchecked" })
class NotificationTests extends SaleFlowTest {

    @Autowired
    NotificationQueue queue;
    @Autowired
    TransactionTemplate tx;

    private final String run = UUID.randomUUID().toString();

    @BeforeEach
    void perfectProvider() {
        provider(0, 0, 0);
    }

    private void provider(int latencyMs, double failureRate, int maxPerSecond) {
        http.put().uri("/mock-mail/config").body(Map.of("latencyMs", latencyMs, "failureRate", failureRate, "maxPerSecond", maxPerSecond))
                .retrieve().toBodilessEntity();
    }

    private void enqueue(Message... messages) {
        tx.executeWithoutResult(s -> queue.enqueue(List.of(messages)));
    }

    private Message message(int i, Priority priority) {
        return new Message(USER, priority, run + ":" + i, "subject " + run, "body " + i, Instant.now(), null);
    }

    private long count(String status) {
        return jdbc.sql("SELECT count(*) FROM notification WHERE dedup_key LIKE ? AND status = ?").params(run + ":%", status).query(Long.class).single();
    }

    private long delivered() {
        return jdbc.sql("SELECT count(*) FROM mock_mail WHERE subject = ?").param("subject " + run).query(Long.class).single();
    }

    private List<String> inbox(long user) {
        return ((List<Map>) http.get().uri("/mock-mail/inbox?to=user-" + user + "@dev.invalid").retrieve().body(List.class)).stream()
                .map(m -> (String) m.get("subject")).toList();
    }

    /** Nhà cung cấp lỗi 40%, một nửa số lỗi xảy ra sau khi đã nhận thư, và còn chặn gửi nhanh: mỗi người vẫn nhận đúng một thư. */
    @Test
    void everyMessageArrivesOnceDespiteAFlakyProvider() {
        provider(5, 0.4, 60);
        Message[] all = IntStream.range(0, 60).mapToObj(i -> message(i, Priority.BULK)).toArray(Message[]::new);
        enqueue(all);
        enqueue(all); // cùng dedupKey
        sleep(500);
        provider(0, 0, 0);
        await("all sent", () -> count("SENT") == 60);
        assertThat(delivered()).isEqualTo(60);
    }

    @Test
    void urgentMessagesOvertakeABulkCampaign() {
        enqueue(IntStream.range(0, 400).mapToObj(i -> message(i, Priority.BULK)).toArray(Message[]::new));
        enqueue(message(1_000, Priority.HIGH));
        await("urgent sent", () -> jdbc.sql("SELECT status FROM notification WHERE dedup_key = ?").param(run + ":1000").query(String.class).single().equals("SENT"));
        assertThat(count("SENT")).isLessThan(200);
        long start = System.nanoTime();
        long before = count("SENT");
        await("campaign sent", () -> count("SENT") == 401);
        double seconds = (System.nanoTime() - start) / 1e9;
        assertThat((401 - before) / seconds).as("messages per second").isLessThan(130); // giới hạn 100, cộng nửa giây dồn lại
    }

    @Test
    void staleOrUndeliverableMessagesAreDropped() {
        Instant now = Instant.now();
        enqueue(new Message(USER, Priority.BULK, run + ":late", "subject " + run, "too late", now, now.minusSeconds(1)),
                new Message(USER, Priority.BULK, run + ":later", "subject " + run, "tomorrow", now.plusSeconds(86_400), null));
        await("expired", () -> count("EXPIRED") == 1);
        provider(0, 1, 0);
        enqueue(message(1, Priority.HIGH));
        await("tried", () -> jdbc.sql("SELECT attempts FROM notification WHERE dedup_key = ?").param(run + ":1").query(Integer.class).single() >= 2);
        jdbc.sql("UPDATE notification SET attempts = 5, send_at = now() WHERE dedup_key = ?").param(run + ":1").update();
        await("gave up", () -> count("FAILED") == 1);
        assertThat(count("PENDING")).isEqualTo(1); // hẹn ngày mai
    }

    @Test
    void oldMailIsForgottenButNotWhatIsStillWaiting() {
        enqueue(message(1, Priority.HIGH), new Message(USER, Priority.BULK, run + ":later", "subject " + run, "tomorrow", Instant.now().plusSeconds(86_400), null));
        await("sent", () -> count("SENT") == 1);
        queue.deleteFinished(Instant.now().minusSeconds(3_600), 1_000);
        assertThat(count("SENT")).as("còn mới").isEqualTo(1);
        while (queue.deleteFinished(Instant.now().plusSeconds(1), 1_000) > 0) { }
        assertThat(count("SENT")).isZero();
        assertThat(count("PENDING")).isEqualTo(1);
    }

    /** App chết sau khi nhận việc: hết hạn thuê thì việc quay lại hàng. */
    @Test
    void workOfACrashedSenderIsPickedUpAgain() {
        enqueue(new Message(USER, Priority.HIGH, run + ":crash", "subject " + run, "x", Instant.now().plusSeconds(1), null));
        Instant later = Instant.now().plusSeconds(2);
        assertThat(queue.claim(Priority.HIGH, later, later, 100)).isNotEmpty(); // nhận rồi không gửi
        assertThat(count("SENT")).isZero();
        await("sent by another", () -> count("SENT") == 1);
        assertThat(delivered()).isEqualTo(1);
    }

    /** Việc đã nhận thì instance khác không nhận nữa cho tới khi hết hạn thuê, kể cả khi lần gửi còn đang chạy. */
    @Test
    void aMessageBeingSentIsNotClaimedAgain() {
        provider(400, 0, 0);
        enqueue(message(1, Priority.HIGH));
        await("being sent", () -> attempts() == 1);
        assertThat(count("PENDING")).isEqualTo(1);
        assertThat(queue.claim(Priority.HIGH, Instant.now(), Instant.now(), 100)).isEmpty();
        await("sent", () -> count("SENT") == 1);
        assertThat(attempts()).isEqualTo(1);
    }

    private int attempts() {
        return jdbc.sql("SELECT attempts FROM notification WHERE dedup_key = ?").param(run + ":1").query(Integer.class).single();
    }

    // ---------- tin user đăng ký ----------

    private int put(String path, long user) {
        return call(HttpMethod.PUT, path, user, "unused", null).getStatusCode().value();
    }

    @Test
    void remindsBeforeTheSaleOpens() {
        long phase = ((Number) admin("/api/admin/performances/" + perf + "/sale-phases", Map.of("startsAt", Instant.now().plusSeconds(4_000).toString(),
                "endsAt", Instant.now().plusSeconds(5_000).toString(), "perUserLimit", 4)).get("id")).longValue();
        String path = "/api/sale-phases/" + phase + "/reminder";
        assertThat(put(path, 41)).isEqualTo(204);
        assertThat(put(path, 41)).isEqualTo(204);
        assertThat(put(path, 42)).isEqualTo(204);
        assertThat(call(HttpMethod.DELETE, path, 42, "unused", null).getStatusCode().value()).isEqualTo(204);
        var sendAt = jdbc.sql("SELECT send_at FROM notification WHERE dedup_key LIKE ?").param("sale-opening:" + phase + ":%")
                .query(java.sql.Timestamp.class).list();
        assertThat(sendAt).hasSize(1); // hai lần bấm, một lời nhắc; user 42 đã bỏ
        assertThat(sendAt.getFirst().toInstant()).isBetween(Instant.now().plusSeconds(3_000), Instant.now().plusSeconds(3_200));

        jdbc.sql("UPDATE notification SET send_at = now() WHERE dedup_key = ?").param("sale-opening:" + phase + ":41").update();
        await("reminded", () -> inbox(41).contains("Sắp mở bán: Concert"));
        assertThat(inbox(42)).isEmpty();

        long open = jdbc.sql("SELECT min(id) FROM sale_phase WHERE performance_id = ?").param(perf).query(Long.class).single();
        assertThat(put("/api/sale-phases/" + open + "/reminder", 41)).isEqualTo(409);
        assertThat(put("/api/sale-phases/999999999/reminder", 41)).isEqualTo(404);
    }

    @Test
    void watchersHearAboutReturnedTicketsInTheOrderTheyAsked() {
        // Bán hết: 100 vé đứng và 30 ghế
        jdbc.sql("UPDATE ga_inventory SET available = 0 WHERE id = ?").param(ga).update();
        jdbc.sql("UPDATE seat_inventory SET status = 'BLOCKED' WHERE performance_id = ?").param(perf).update();
        String path = "/api/performances/" + perf + "/restock-watch";
        for (long user = 51; user <= 55; user++) {
            assertThat(put(path, user)).isEqualTo(204);
        }
        call(HttpMethod.DELETE, path, 52, "unused", null);
        assertThat(put("/api/performances/999999999/restock-watch", 51)).isEqualTo(404);
        sleep(600);
        assertThat(inbox(51)).isEmpty();

        jdbc.sql("UPDATE ga_inventory SET available = 1 WHERE id = ?").param(ga).update();
        await("first two told", () -> inbox(51).size() == 1 && inbox(53).size() == 1); // mỗi vòng 2 người
        jdbc.sql("UPDATE ga_inventory SET available = 0 WHERE id = ?").param(ga).update();
        assertThat(inbox(52)).isEmpty();
        assertThat(inbox(51)).containsExactly("Vừa có vé: Concert");
        jdbc.sql("UPDATE ga_inventory SET available = 100 WHERE id = ?").param(ga).update();
        await("everyone told once", () -> inbox(54).size() == 1 && inbox(55).size() == 1);
        assertThat(jdbc.sql("SELECT count(*) FROM restock_watch WHERE performance_id = ?").param(perf).query(Long.class).single()).isZero();
        assertThat(inbox(51)).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM notification WHERE dedup_key LIKE ? GROUP BY split_part(dedup_key, ':', 4)")
                .param("restock:" + perf + ":%").query(Long.class).list()).as("people told per round").containsExactly(2L, 2L);
    }
}
