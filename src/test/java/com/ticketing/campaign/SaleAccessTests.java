package com.ticketing.campaign;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.SaleFlowTest;

/** Presale và Verified Fan. Suất diễn của lớp cha có đợt GENERAL đang mở; ở đây xoá nó để đặt đợt khác. */
@TestPropertySource(properties = "ticketing.campaign.lottery-interval=200ms")
@SuppressWarnings({ "unchecked", "rawtypes" })
class SaleAccessTests extends SaleFlowTest {

    private static final HexFormat HEX = HexFormat.of();

    @BeforeEach
    void removeGeneralPhase() {
        jdbc.sql("DELETE FROM sale_phase WHERE performance_id = ?").param(perf).update();
    }

    private Map<String, Object> window(String kind, long from, long to) {
        return new java.util.HashMap<>(Map.of("kind", kind, "startsAt", Instant.now().plusSeconds(from).toString(),
                "endsAt", Instant.now().plusSeconds(to).toString(), "perUserLimit", 2));
    }

    private ResponseEntity<Map> create(Map<String, Object> phase) {
        return call(HttpMethod.POST, "/api/admin/performances/" + perf + "/sale-phases", 0, "-", phase);
    }

    private static long id(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return ((Number) res.getBody().get("id")).longValue();
    }

    private ResponseEntity<Map> tryHold(long user) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/holds", user, UUID.randomUUID().toString(),
                Map.of("gaInventoryId", ga, "quantity", 1));
    }

    private ResponseEntity<Map> register(long phase, long user, String device) {
        return http.post().uri("/api/sale-phases/{p}/registration", phase).header("X-User-Id", String.valueOf(user))
                .header("X-Device-Id", device).retrieve().toEntity(Map.class);
    }

    private Map lottery(long phase) {
        return http.get().uri("/api/sale-phases/{p}/lottery", phase).retrieve().body(Map.class);
    }

    private String status(long phase, long user) {
        return (String) call(HttpMethod.GET, "/api/sale-phases/" + phase + "/registration", user, "-", null).getBody().get("status");
    }

    @Test
    void presaleIsOnlyForUsersWithTheCode() {
        var spec = window("PRESALE", -10, 3600);
        assertProblem(create(spec), 400, "invalid-request");
        spec.put("accessCode", "FANCLUB-2026");
        var created = create(spec);
        long phase = id(created);
        assertThat(created.getBody().toString()).doesNotContain("FANCLUB");

        assertProblem(tryHold(1), 403, "sale-access-required");
        String path = "/api/sale-phases/" + phase + "/access";
        assertProblem(call(HttpMethod.POST, path, 1, "-", Map.of("accessCode", "guess")), 403, "invalid-access-code");
        assertProblem(call(HttpMethod.POST, path, 1, "-", Map.of()), 403, "invalid-access-code");
        for (int i = 0; i < 2; i++) {
            assertThat(call(HttpMethod.POST, path, 1, "-", Map.of("accessCode", "FANCLUB-2026")).getStatusCode().value()).isEqualTo(204);
        }
        assertThat(tryHold(1).getStatusCode().value()).isEqualTo(201);
        assertProblem(tryHold(2), 403, "sale-access-required"); // mã của user 1 không mở cho user 2
    }

    @Test
    void phasesOfDifferentKindsMayFollowButNotOverlap() {
        var presale = window("PRESALE", -10, 100);
        presale.put("accessCode", "x");
        id(create(presale));
        assertProblem(create(window("GENERAL", 50, 200)), 409, "sale-phase-overlap");
        id(create(window("GENERAL", 101, 200)));
    }

    /** Kết quả tính lại được từ seed công khai, và máy có quá nhiều tài khoản bị loại. */
    @Test
    void lotteryIsVerifiableAndIgnoresAccountFarms() throws Exception {
        var spec = window("VERIFIED_FAN", 1_000, 2_000);
        assertProblem(create(spec), 400, "invalid-request");
        spec.put("registrationEndsAt", Instant.now().plusSeconds(500).toString());
        spec.put("winnerCount", 10);
        long phase = id(create(spec));
        concurrently(i -> register(phase, 100 + i, "phone-" + i), 40);
        concurrently(i -> register(phase, 200 + i, "farm"), 40);
        assertThat(register(phase, 100, "phone-0").getBody()).containsEntry("status", "PENDING"); // đăng ký lại
        assertThat(lottery(phase)).containsEntry("registrations", 80).containsEntry("seed", null);
        String promised = (String) lottery(phase).get("seedHash");

        jdbc.sql("UPDATE sale_phase SET registration_ends_at = now() - interval '1 second' WHERE id = ?").param(phase).update();
        await("drawn", () -> lottery(phase).get("drawnAt") != null);
        byte[] seed = HEX.parseHex((String) lottery(phase).get("seed"));
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        assertThat(HEX.formatHex(sha.digest(seed))).isEqualTo(promised);
        List<Long> expected = LongStream.range(100, 140).boxed().sorted(Comparator.comparing(u -> {
            sha.update(seed);
            return HEX.formatHex(sha.digest(String.valueOf(u).getBytes()));
        })).limit(10).sorted().toList();
        assertThat(jdbc.sql("SELECT user_id FROM sale_phase_access WHERE sale_phase_id = ? ORDER BY 1").param(phase)
                .query(Long.class).list()).isEqualTo(expected);

        assertThat(status(phase, expected.getFirst())).isEqualTo("WON");
        assertThat(status(phase, 200)).isEqualTo("LOST");
        assertProblem(register(phase, 999, "late"), 409, "registration-closed");

        jdbc.sql("UPDATE sale_phase SET starts_at = now() - interval '1 millisecond' WHERE id = ?").param(phase).update();
        await("phase cache expired", () -> tryHold(expected.getFirst()).getStatusCode().value() == 201);
        assertProblem(tryHold(200), 403, "sale-access-required");
    }

    /** Đăng ký đua với bốc thăm: ai được báo thành công thì chắc chắn có trong danh sách bốc. */
    @Test
    void everyAcceptedRegistrationTakesPartInTheDraw() throws Exception {
        var spec = window("VERIFIED_FAN", 1_000, 2_000);
        spec.put("registrationEndsAt", Instant.now().plusSeconds(500).toString());
        spec.put("winnerCount", 1_000);
        long phase = id(create(spec));
        var accepted = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
        concurrently(i -> {
            if (i == 0) {
                Thread.sleep(150);
                return jdbc.sql("UPDATE sale_phase SET registration_ends_at = now() - interval '1 second' WHERE id = ?").param(phase).update();
            }
            Thread.sleep(i * 2L);
            return register(phase, i, "d" + i).getStatusCode().is2xxSuccessful() && accepted.add((long) i);
        }, 300);
        await("drawn", () -> lottery(phase).get("drawnAt") != null);
        assertThat(accepted).isNotEmpty().hasSizeLessThan(299);
        assertThat(jdbc.sql("SELECT user_id FROM sale_phase_access WHERE sale_phase_id = ?").param(phase).query(Long.class).list())
                .containsExactlyInAnyOrderElementsOf(accepted);
    }
}
