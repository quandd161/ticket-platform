package com.ticketing.campaign;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;

/** Sửa và xoá đợt bán chưa mở, đổi giờ đóng của đợt đang mở. Suất diễn của lớp cha có một đợt GENERAL đang mở, đóng sau một giờ. */
@TestPropertySource(properties = "ticketing.campaign.lottery-interval=200ms")
@SuppressWarnings({ "unchecked", "rawtypes" })
class SalePhaseEditTests extends SaleFlowTest {

    private static final Duration LEAD = Duration.ofMinutes(15);

    @Autowired
    TransactionTemplate tx;
    @Autowired
    SaleClosing sales;

    private final Instant opens = Instant.ofEpochSecond(Instant.now().getEpochSecond()).plusSeconds(7_200);

    private Map<String, Object> spec(String kind, Instant from, Instant to) {
        return new HashMap<>(Map.of("kind", kind, "startsAt", from.toString(), "endsAt", to.toString(), "perUserLimit", 2));
    }

    private Map<String, Object> spec(Instant from) {
        return spec("GENERAL", from, from.plusSeconds(3_600));
    }

    private String phases() {
        return "/api/admin/performances/" + perf + "/sale-phases";
    }

    private long create(Map<String, Object> spec) {
        return ((Number) admin(phases(), spec).get("id")).longValue();
    }

    private ResponseEntity<Map> edit(long phase, Map<String, Object> spec) {
        return call(HttpMethod.PUT, phases() + "/" + phase, USER, "-", spec);
    }

    private ResponseEntity<Map> delete(long phase) {
        return call(HttpMethod.DELETE, phases() + "/" + phase, USER, "-", null);
    }

    private static void ok(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().is2xxSuccessful()).as("%s", res.getBody()).isTrue();
    }

    private List<Map> shown() {
        return (List<Map>) http.get().uri("/api/performances/{p}", perf).retrieve().body(Map.class).get("salePhases");
    }

    private ResponseEntity<Map> tryHold(long user) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/holds", user, UUID.randomUUID().toString(), Map.of("gaInventoryId", ga, "quantity", 1));
    }

    private ResponseEntity<Map> remind(long phase, long user) {
        return call(HttpMethod.PUT, "/api/sale-phases/" + phase + "/reminder", user, "-", null);
    }

    private record Reminder(UUID id, String status, Instant sendAt, Instant expiresAt, String body) {
    }

    private List<Reminder> reminders(long phase) {
        return jdbc.sql("SELECT id, status, send_at, expires_at, body FROM notification WHERE starts_with(dedup_key, ?) ORDER BY dedup_key")
                .param("sale-opening:" + phase + ":")
                .query((rs, i) -> new Reminder(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(),
                        rs.getString(5))).list();
    }

    @Test
    void anUnopenedPhaseCanBeMovedAndResized() {
        long phase = create(spec(opens));
        var changed = spec(opens.plusSeconds(600));
        changed.put("perUserLimit", 7);
        for (int i = 0; i < 2; i++) { // gửi lại cũng vậy
            ok(edit(phase, changed));
        }
        assertThat(shown()).hasSize(2).last().satisfies(p -> assertThat(p).containsEntry("id", (int) phase).containsEntry("perUserLimit", 7)
                .containsEntry("startsAt", opens.plusSeconds(600).toString()));

        assertProblem(edit(phase, spec(Instant.now().plusSeconds(60))), 409, "sale-phase-overlap");
        assertProblem(edit(phase, spec("GENERAL", opens, opens)), 400, "invalid-request");
        assertProblem(edit(phase, Map.of("perUserLimit", 1)), 400, "invalid-request");
        assertProblem(edit(999_999_999, changed), 404, "not-found");
        assertThat(shown().getLast()).containsEntry("startsAt", opens.plusSeconds(600).toString());
        long mine = perf;
        createPerformanceOnSale(); // suất khác
        assertProblem(edit(phase, changed), 404, "not-found");
        assertProblem(delete(phase), 404, "not-found");
        perf = mine;
        assertThat(shown()).hasSize(2);
    }

    /** Đợt đang mở của lớp cha, đúng như API trả về. */
    private Map<String, Object> open() {
        return new HashMap<>(shown().getFirst());
    }

    private static long id(Map<String, Object> phase) {
        return ((Number) phase.get("id")).longValue();
    }

    private static Map<String, Object> with(Map<String, Object> phase, String field, Object value) {
        var copy = new HashMap<>(phase);
        copy.put(field, value);
        return copy;
    }

    /** Instance khác còn nhớ lịch cũ 5 giây, nên đợt đang mở hay sắp mở chỉ đổi được giờ đóng. */
    @Test
    void aPhaseThatIsOpenOrAboutToOpenKeepsEverythingButItsEnd() {
        var open = open();
        assertProblem(edit(id(open), with(open, "startsAt", opens.toString())), 409, "sale-phase-started");
        assertProblem(edit(id(open), with(open, "startsAt", Instant.now().minusSeconds(5).toString())), 409, "sale-phase-started");
        assertProblem(edit(id(open), with(open, "perUserLimit", 9)), 409, "sale-phase-started");
        assertProblem(delete(id(open)), 409, "sale-phase-started");
        assertThat(open()).isEqualTo(open);
        jdbc.sql("DELETE FROM sale_phase WHERE id = ?").param(id(open)).update();
        var presale = spec("PRESALE", Instant.now().plusSeconds(8), opens);
        presale.put("accessCode", "old");
        long soon = create(presale);
        assertProblem(edit(soon, with(presale, "startsAt", opens.minusSeconds(1).toString())), 409, "sale-phase-started");
        assertProblem(edit(soon, with(presale, "accessCode", "new")), 409, "sale-phase-started");
        assertProblem(edit(soon, with(presale, "endsAt", Instant.EPOCH.toString())), 400, "invalid-request"); // chưa mở thì chưa có gì để kết thúc
        assertProblem(delete(soon), 409, "sale-phase-started");
        ok(edit(soon, with(presale, "endsAt", opens.plusSeconds(60).toString())));
        assertThat(open()).containsEntry("endsAt", opens.plusSeconds(60).toString());
    }

    @Test
    void anOpenPhaseCanBeExtended() {
        var open = open();
        long phase = id(open);
        long next = create(spec(opens));
        jdbc.sql("UPDATE sale_phase SET ends_at = now() + interval '20 seconds' WHERE id = ?").param(phase).update();
        var longer = with(open, "endsAt", opens.minusSeconds(60).toString());
        for (int i = 0; i < 2; i++) {
            ok(edit(phase, longer));
        }
        assertThat(open()).containsEntry("endsAt", longer.get("endsAt")).containsEntry("startsAt", open.get("startsAt"));
        assertThat(tryHold(1).getStatusCode().value()).isEqualTo(201);
        assertProblem(edit(phase, with(open, "endsAt", opens.plusSeconds(1).toString())), 409, "sale-phase-overlap");
        ok(delete(next));
        ok(edit(phase, with(open, "endsAt", opens.plusSeconds(1).toString())));
        // Bộ đếm vé trong Redis của người mua sớm sống theo giờ đóng cũ, nên phải nhớ giờ sớm nhất chứ không phải giờ ngay trước.
        assertThat(jdbc.sql("SELECT earliest_end < now() + interval '1 minute' FROM sale_phase WHERE id = ?").param(phase).query(Boolean.class).single()).isTrue();
    }

    @Test
    void endingAPhaseNowStopsNewHoldsOnly() {
        var open = open();
        long phase = id(open);
        var held = tryHold(1);
        assertThat(held.getStatusCode().value()).isEqualTo(201); // lịch đã vào cache
        var ended = with(open, "endsAt", open.get("startsAt")); // giờ đã qua
        ok(edit(phase, ended));
        var now = open();
        assertThat(Instant.parse((String) now.get("endsAt"))).isBetween(Instant.now().minusSeconds(30), Instant.now());
        assertProblem(tryHold(2), 403, "sale-not-open");
        ok(edit(phase, ended)); // gửi lại: không dời giờ đóng thêm lần nữa
        assertThat(open()).isEqualTo(now);
        assertProblem(edit(phase, open), 409, "sale-phase-ended");
        assertProblem(edit(phase, with(ended, "perUserLimit", 9)), 409, "sale-phase-started");

        var order = checkout(UUID.fromString((String) held.getBody().get("holdId")), 1, UUID.randomUUID().toString());
        assertThat(order.getStatusCode().value()).as("%s", order.getBody()).isEqualTo(201);
        create(spec("GENERAL", Instant.now().plusSeconds(1), Instant.now().plusSeconds(60))); // chỗ trống dùng lại được
    }

    @Test
    void openingEarlySellsRightAway() {
        jdbc.sql("DELETE FROM sale_phase WHERE performance_id = ?").param(perf).update();
        long phase = create(spec(opens));
        assertProblem(tryHold(1), 403, "sale-not-open"); // lịch cũ đã vào cache
        ok(remind(phase, 21));
        ok(edit(phase, spec(Instant.now().minusSeconds(1))));
        assertThat(tryHold(1).getStatusCode().value()).isEqualTo(201);
        await("reminded although the old time has not come", () -> reminders(phase).getFirst().status().equals("SENT"));
    }

    @Test
    void aDeletedPhaseIsGoneWithItsCodesAndReminders() {
        var presale = spec("PRESALE", opens, opens.plusSeconds(60));
        presale.put("accessCode", "old");
        long phase = create(presale);
        ok(call(HttpMethod.POST, "/api/sale-phases/" + phase + "/access", 1, "-", Map.of("accessCode", "old")));
        ok(remind(phase, 1));
        for (int i = 0; i < 2; i++) {
            assertThat(delete(phase).getStatusCode().value()).isEqualTo(204);
        }
        assertThat(shown()).hasSize(1);
        assertThat(reminders(phase)).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM sale_phase_access WHERE sale_phase_id = ?").param(phase).query(Integer.class).single()).isZero();
        assertProblem(remind(phase, 1), 404, "not-found");
        create(spec(opens)); // chỗ trống dùng lại được
    }

    @Test
    void theAccessCodeCanBeReplaced() {
        var presale = spec("PRESALE", opens, opens.plusSeconds(60));
        presale.put("accessCode", "old");
        long phase = create(presale);
        String path = "/api/sale-phases/" + phase + "/access";
        presale.remove("accessCode");
        ok(edit(phase, presale)); // không nói gì tới mã thì mã giữ nguyên
        ok(call(HttpMethod.POST, path, 1, "-", Map.of("accessCode", "old")));
        presale.put("accessCode", "new");
        ok(edit(phase, presale));
        assertProblem(call(HttpMethod.POST, path, 2, "-", Map.of("accessCode", "old")), 403, "invalid-access-code");
        ok(call(HttpMethod.POST, path, 2, "-", Map.of("accessCode", "new")));
        assertThat(jdbc.sql("SELECT user_id FROM sale_phase_access WHERE sale_phase_id = ? ORDER BY 1").param(phase).query(Long.class).list()).containsExactly(1L, 2L);
    }

    /** Seed đã công bố thì không đổi theo, và kết quả đã bốc thì không ai sửa được điều kiện bốc. */
    @Test
    void editingALotteryKeepsItsPromise() {
        var spec = spec("VERIFIED_FAN", opens, opens.plusSeconds(60));
        spec.put("registrationEndsAt", opens.minusSeconds(600).toString());
        spec.put("winnerCount", 10);
        long phase = create(spec);
        String lottery = "/api/sale-phases/" + phase + "/lottery";
        Object promised = call(HttpMethod.GET, lottery, 1, "-", null).getBody().get("seedHash");
        assertThat(http.post().uri("/api/sale-phases/{p}/registration", phase).header("X-User-Id", "5").header("X-Device-Id", "d5").retrieve()
                .toBodilessEntity().getStatusCode().is2xxSuccessful()).isTrue();
        assertProblem(delete(phase), 409, "sale-phase-registered");
        assertProblem(edit(phase, spec("VERIFIED_FAN", opens.minusSeconds(900), opens)), 400, "invalid-request"); // mở trước hạn đăng ký

        spec.put("winnerCount", 20);
        spec.put("registrationEndsAt", Instant.now().minusSeconds(1).toString());
        ok(edit(phase, spec));
        await("drawn", () -> call(HttpMethod.GET, lottery, 1, "-", null).getBody().get("drawnAt") != null);
        assertThat(call(HttpMethod.GET, lottery, 1, "-", null).getBody()).containsEntry("seedHash", promised).containsEntry("winnerCount", 20);
        spec.put("winnerCount", 30);
        assertProblem(edit(phase, spec), 409, "lottery-drawn");
        ok(edit(phase, spec("VERIFIED_FAN", opens.plusSeconds(60), opens.plusSeconds(120)))); // giờ bán thì vẫn dời được
    }

    @Test
    void remindersFollowThePhase() {
        long phase = create(spec(opens));
        ok(remind(phase, 11));
        ok(remind(phase, 12));
        jdbc.sql("UPDATE notification SET status = 'SENT' WHERE dedup_key = ?").param("sale-opening:" + phase + ":12").update();
        var before = reminders(phase);
        var limitOnly = spec(opens);
        limitOnly.put("perUserLimit", 9);
        ok(edit(phase, limitOnly));
        assertThat(reminders(phase)).isEqualTo(before); // giờ mở không đổi thì thư cũng không

        Instant later = opens.plusSeconds(86_400);
        ok(edit(phase, spec(later)));
        assertThat(reminders(phase)).hasSize(2).allSatisfy(r -> { // cả người đã được báo giờ cũ
            assertThat(r.status()).isEqualTo("PENDING");
            assertThat(r.sendAt()).isEqualTo(later.minus(LEAD));
            assertThat(r.expiresAt()).isEqualTo(later);
            assertThat(r.body()).isNotEqualTo(before.getFirst().body());
            assertThat(before).noneMatch(old -> old.id().equals(r.id())); // id là khoá chống gửi trùng ở nhà cung cấp
        });
    }

    /** Lời nhắc đặt đúng lúc đợt đang bị dời, bị xoá hay suất đang bị huỷ: phải chờ, rồi theo kết quả cuối cùng. */
    @Test
    void aReminderSetWhileThePhaseChangesSeesTheOutcome() {
        long phase = create(spec(opens));
        Instant later = opens.plusSeconds(1_800);
        ok(during(() -> jdbc.sql("UPDATE sale_phase SET starts_at = ?, ends_at = ? WHERE id = ?")
                .params(java.sql.Timestamp.from(later), java.sql.Timestamp.from(later.plusSeconds(60)), phase).update(), () -> remind(phase, 11)));
        assertThat(reminders(phase)).singleElement().satisfies(r -> assertThat(r.expiresAt()).isEqualTo(later));

        long other = phase;
        assertProblem(during(() -> sales.closeSale(perf), () -> remind(other, 12)), 404, "not-found");
        assertProblem(edit(phase, spec(opens)), 409, "sale-closed");
        jdbc.sql("DELETE FROM sale_closed WHERE performance_id = ?").param(perf).update();
        assertProblem(during(() -> sales.closeSale(perf), () -> edit(other, spec(opens))), 409, "sale-closed");
        jdbc.sql("DELETE FROM sale_closed WHERE performance_id = ?").param(perf).update();
        assertProblem(during(() -> jdbc.sql("DELETE FROM sale_phase WHERE id = ?").param(phase).update(), () -> remind(other, 13)), 404, "not-found");
    }

    /** Làm {@code change}, để {@code request} vướng khoá của nó, rồi mới commit. */
    private ResponseEntity<Map> during(Runnable change, Supplier<ResponseEntity<Map>> request) {
        CompletableFuture<ResponseEntity<Map>> answer = tx.execute(s -> {
            change.run();
            int me = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            var waiting = CompletableFuture.supplyAsync(request);
            // pg_locks chứ không phải pg_stat_activity: bảng kia đứng yên suốt transaction
            await("request waits for the lock", () -> jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid))").param(me)
                    .query(Integer.class).single() > 0);
            return waiting;
        });
        return answer.join();
    }
}
