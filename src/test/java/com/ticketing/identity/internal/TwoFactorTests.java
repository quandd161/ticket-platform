package com.ticketing.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.ticketing.TestcontainersConfiguration;

/** Đăng nhập hai lớp (ADR-0032). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = { "ticketing.identity.trust-user-header=false",
        "ticketing.identity.admin-email=", "ticketing.identity.ended-sessions-refresh=1h" })
@SuppressWarnings({ "unchecked", "rawtypes" })
class TwoFactorTests {

    private static final String PASSWORD = "correct horse";

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    EndedSessionCache ended;

    private RestClient http;

    /** Một người, và điện thoại của họ. */
    private final class Person {
        final String email = "2fa" + System.nanoTime() + "@example.com";
        final long id;
        Map session;
        byte[] secret;
        List<String> recovery;

        Person(String role) {
            session = post(null, "/api/auth/register", Map.of("email", email, "password", PASSWORD)).getBody();
            id = ((Number) session.get("userId")).longValue();
            jdbc.sql("UPDATE user_account SET email_verified_at = now(), role = ? WHERE id = ?").params(role, id).update();
            session = login(null).getBody();
        }

        ResponseEntity<Map> login(String code) {
            var body = new HashMap<>(Map.of("email", email, "password", PASSWORD));
            if (code != null) {
                body.put("code", code);
            }
            return post(null, "/api/auth/login", body);
        }

        byte[] setup(String code) {
            var res = post(session, "/api/auth/two-factor/setup", code == null ? Map.of("password", PASSWORD) : Map.of("password", PASSWORD, "code", code));
            assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
            assertThat((String) res.getBody().get("uri")).startsWith("otpauth://totp/Ticketing:2fa").contains("%40example.com?secret=" + res.getBody().get("secret"));
            assertThat((String) res.getBody().get("qr")).startsWith("<svg");
            return unbase32((String) res.getBody().get("secret"));
        }

        Person turnOn() {
            byte[] fresh = setup(null);
            var res = post(session, "/api/auth/two-factor/turn-on", Map.of("code", now(fresh)));
            assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
            secret = fresh;
            session = (Map) res.getBody().get("session");
            recovery = (List<String>) res.getBody().get("recoveryCodes");
            return this;
        }

        /** Mã đang hiện; mỗi lần gọi là một mã mới, như thể đã chờ 30 giây. */
        String code() {
            jdbc.sql("UPDATE two_factor SET last_step = 0 WHERE user_id = ?").param(id).update();
            return now(secret);
        }

        List<String> mails() {
            return jdbc.sql("SELECT subject FROM notification WHERE user_id = ? ORDER BY id").param(id).query(String.class).list();
        }

        void waitOutTheBlock() {
            jdbc.sql("UPDATE two_factor SET attempts_since = attempts_since - interval '15 minutes' WHERE user_id = ?").param(id).update();
        }
    }

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (req, res) -> { }).build();
    }

    private static String now(byte[] secret) {
        return Totp.code(secret, Totp.step(Instant.now()));
    }

    /** Không trùng mã nào đang nhận được. */
    private static String wrong(byte[] secret) {
        for (int i = 0;; i++) {
            String guess = "%06d".formatted(i);
            if (Totp.match(secret, guess, Instant.now()).isEmpty() && Totp.match(secret, guess, Instant.now().plusSeconds(60)).isEmpty()) {
                return guess;
            }
        }
    }

    private static byte[] unbase32(String text) {
        var out = new ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (char c : text.toCharArray()) {
            buffer = (buffer << 5 | "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c)) & 0xffff;
            if ((bits += 5) >= 8) {
                out.write(buffer >> (bits -= 8));
            }
        }
        return out.toByteArray();
    }

    private ResponseEntity<Map> call(HttpMethod method, Map as, String path, Object body) {
        var req = http.method(method).uri(path);
        if (as != null) {
            req.header("Authorization", "Bearer " + as.get("accessToken"));
        }
        return (body == null ? req : req.body(body)).retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> post(Map as, String path, Object body) {
        return call(HttpMethod.POST, as, path, body);
    }

    private static void refused(ResponseEntity<Map> res, int status, String type) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(status);
        assertThat(res.getBody()).containsEntry("title", type);
    }

    private int adminStatus(Map session) {
        return call(HttpMethod.GET, session, "/api/admin/organizers", null).getStatusCode().value();
    }

    private void assertEnded(Map session) {
        refused(call(HttpMethod.GET, session, "/api/tickets/mine", null), 401, "unauthenticated");
    }

    // ---------- bắt buộc với admin ----------

    @Test
    void anAdminCanDoNothingAsAdminUntilItIsOn() {
        Person boss = new Person("ADMIN");
        assertThat(boss.session).containsEntry("role", "ADMIN").containsEntry("twoFactor", false);
        for (String path : new String[] { "/api/admin/organizers", "/api/admin/invariants/1", "/api/gate/performances/1/bundle", "/mock-mail/inbox?to=a@b.c" }) {
            refused(call(HttpMethod.GET, boss.session, path, null), 403, "two-factor-not-set-up");
        }
        assertThat(call(HttpMethod.GET, boss.session, "/api/tickets/mine", null).getStatusCode().value()).as("việc của người mua thì vẫn được").isEqualTo(200);

        Map before = boss.session;
        boss.turnOn();
        assertThat(boss.session).containsEntry("twoFactor", true).containsEntry("role", "ADMIN");
        assertThat(adminStatus(boss.session)).isEqualTo(200);
        assertThat(call(HttpMethod.GET, boss.session, "/api/gate/performances/1/bundle", null).getStatusCode().value()).isEqualTo(200);
        assertEnded(before);
        assertThat(boss.mails()).contains("Đã bật đăng nhập hai lớp");
        refused(post(boss.session, "/api/auth/two-factor/turn-off", Map.of("code", boss.code())), 409, "two-factor-mandatory");
        assertThat(jdbc.sql("SELECT secret FROM two_factor WHERE user_id = ?").param(boss.id).query(byte[].class).single())
                .as("khoá trong DB đã mã hoá").hasSizeGreaterThan(30);
    }

    // ---------- không đường nào bỏ qua được ----------

    @Test
    void everyWayInAsksForTheCode() {
        Person boss = new Person("ADMIN").turnOn();
        refused(boss.login(null), 403, "two-factor-code-required");
        refused(boss.login(" "), 403, "two-factor-code-required");
        refused(boss.login(wrong(boss.secret)), 422, "wrong-code");
        refused(post(null, "/api/auth/login", Map.of("email", boss.email, "password", "wrong", "code", boss.code())), 401, "unauthenticated");
        String code = boss.code();
        Map laptop = boss.login(code.substring(0, 3) + " " + code.substring(3)).getBody();
        assertThat(adminStatus(laptop)).isEqualTo(200);

        // Người chiếm được hộp thư đổi được mật khẩu, nhưng không vào được
        post(null, "/api/auth/forgot-password", Map.of("email", boss.email));
        String mailed = jdbc.sql("SELECT code FROM password_reset WHERE user_id = ?").param(boss.id).query(String.class).single();
        refused(post(null, "/api/auth/reset-password", Map.of("email", boss.email, "code", mailed, "password", PASSWORD)), 403, "two-factor-code-required");
        assertEnded(laptop);

        // Phiên đã qua lớp thứ hai thì đổi mật khẩu xong vẫn là phiên như vậy
        Map again = boss.login(boss.code()).getBody();
        Map fresh = post(again, "/api/auth/change-password", Map.of("currentPassword", PASSWORD, "newPassword", PASSWORD)).getBody();
        assertThat(adminStatus(fresh)).isEqualTo(200);
        assertThat(adminStatus(post(fresh, "/api/auth/verify-email", Map.of("code", "000000")).getBody())).isEqualTo(200);
    }

    /** Token mở trước khi bật hai lớp mà một instance chưa kịp biết là đã chết: không đổi được thành phiên mới. */
    @Test
    void aSessionFromBeforeCannotBeRenewed() {
        Person boss = new Person("ADMIN");
        Map before = boss.session;
        boss.turnOn();
        jdbc.sql("UPDATE user_account SET sessions_ended_at = NULL WHERE id = ?").param(boss.id).update();
        ended.refresh(); // như thể chưa đọc được
        refused(post(before, "/api/auth/verify-email", Map.of("code", "1")), 403, "two-factor-code-required");
        String hash = passwordHash(boss);
        refused(post(before, "/api/auth/change-password", Map.of("currentPassword", PASSWORD, "newPassword", "battery staple")), 403, "two-factor-code-required");
        assertThat(passwordHash(boss)).as("mật khẩu cũng không đổi").isEqualTo(hash);
        refused(post(before, "/api/auth/two-factor/setup", Map.of("password", PASSWORD)), 403, "two-factor-code-required");
    }

    private String passwordHash(Person p) {
        return jdbc.sql("SELECT password_hash FROM user_account WHERE id = ?").param(p.id).query(String.class).single();
    }

    // ---------- đoán mò và dùng lại ----------

    @Test
    void eachCodeWorksOnce() throws Exception {
        Person boss = new Person("ADMIN").turnOn();
        refused(boss.login(now(boss.secret)), 422, "code-already-used"); // vừa dùng để bật
        String code = boss.code();
        var answers = new ConcurrentLinkedQueue<Integer>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 4; i++) {
                pool.submit(() -> answers.add(boss.login(code).getStatusCode().value()));
            }
        }
        assertThat(answers).hasSize(4).filteredOn(s -> s == 200).hasSize(1);
    }

    /** Người đoán đã biết mật khẩu. Đoán song song cũng chỉ được 5 lần mỗi 15 phút, và chủ tài khoản nhận thư. */
    @Test
    void aCodeCannotBeGuessed() throws Exception {
        Person boss = new Person("ADMIN").turnOn();
        String guess = wrong(boss.secret);
        var answers = new ConcurrentLinkedQueue<Object>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                String code = i % 2 == 0 ? guess : "AAAAA-AAAAA"; // mã dự phòng cũng tính chung
                pool.submit(() -> answers.add(boss.login(code).getBody().get("title")));
            }
        }
        assertThat(answers).hasSize(20).filteredOn("wrong-code"::equals).hasSize(TwoFactor.MAX_ATTEMPTS);
        assertThat(answers).filteredOn("two-factor-blocked"::equals).hasSize(20 - TwoFactor.MAX_ATTEMPTS);
        assertThat(boss.mails()).filteredOn(m -> m.startsWith("Có người nhập sai mã")).hasSize(1);
        refused(boss.login(boss.code()), 429, "two-factor-blocked");
        refused(boss.login(boss.recovery.getFirst()), 429, "two-factor-blocked");
        boss.waitOutTheBlock();
        assertThat(boss.login(boss.code()).getStatusCode().value()).isEqualTo(200);

        for (int round = 0; round < 3; round++) { // gõ nhầm vài lần rồi đúng thì đếm lại từ đầu
            for (int i = 0; i < TwoFactor.MAX_ATTEMPTS - 1; i++) {
                refused(boss.login(guess), 422, "wrong-code");
            }
            assertThat(boss.login(boss.code()).getStatusCode().value()).isEqualTo(200);
        }
    }

    // ---------- cài đặt ----------

    @Test
    void settingUpNeedsThePasswordAndACodeThatWorks() {
        Person p = new Person("USER");
        refused(post(null, "/api/auth/two-factor/setup", Map.of("password", PASSWORD)), 401, "unauthenticated");
        refused(post(p.session, "/api/auth/two-factor/setup", Map.of("password", "wrong")), 422, "wrong-password");
        refused(post(p.session, "/api/auth/two-factor/turn-on", Map.of("code", "123456")), 410, "two-factor-setup-expired");
        byte[] first = p.setup(null);
        assertThat(p.login(null).getStatusCode().value()).as("cài dở thì chưa bật").isEqualTo(200);
        byte[] second = p.setup(null);
        refused(post(p.session, "/api/auth/two-factor/turn-on", Map.of("code", wrong(second))), 422, "wrong-code");
        if (Totp.match(second, now(first), Instant.now()).isEmpty()) {
            refused(post(p.session, "/api/auth/two-factor/turn-on", Map.of("code", now(first))), 422, "wrong-code"); // QR của lần cài trước
        }
        jdbc.sql("UPDATE two_factor SET pending_until = now() WHERE user_id = ?").param(p.id).update();
        refused(post(p.session, "/api/auth/two-factor/turn-on", Map.of("code", now(second))), 410, "two-factor-setup-expired");
        p.turnOn();
        assertThat(p.recovery).hasSize(10).doesNotHaveDuplicates().allMatch(c -> c.matches("[2-9A-HJ-NP-Z]{5}-[2-9A-HJ-NP-Z]{5}"));

        // Người không phải admin thì tắt được, nhưng phải có mã
        refused(post(p.session, "/api/auth/two-factor/turn-off", Map.of("code", wrong(p.secret))), 422, "wrong-code");
        Map before = p.session;
        p.session = post(p.session, "/api/auth/two-factor/turn-off", Map.of("code", p.code())).getBody();
        assertThat(p.session).containsEntry("twoFactor", false);
        assertEnded(before);
        assertThat(p.login(null).getStatusCode().value()).isEqualTo(200);
        assertThat(p.mails()).contains("Đã tắt đăng nhập hai lớp");
    }

    @Test
    void movingToANewPhone() {
        Person boss = new Person("ADMIN").turnOn();
        byte[] old = boss.secret;
        List<String> oldCodes = boss.recovery;
        refused(post(boss.session, "/api/auth/two-factor/setup", Map.of("password", PASSWORD)), 403, "two-factor-code-required");
        byte[] fresh = boss.setup(boss.code());
        assertThat(boss.login(boss.code()).getStatusCode().value()).as("chưa xác nhận máy mới thì máy cũ vẫn dùng được").isEqualTo(200);
        Map turnedOn = post(boss.session, "/api/auth/two-factor/turn-on", Map.of("code", now(fresh))).getBody();
        boss.secret = fresh;
        boss.recovery = (List<String>) turnedOn.get("recoveryCodes");
        if (Totp.match(fresh, now(old), Instant.now()).isEmpty()) {
            refused(boss.login(now(old)), 422, "wrong-code");
        }
        refused(boss.login(oldCodes.getFirst()), 422, "wrong-code");
        assertThat(boss.login(boss.code()).getStatusCode().value()).isEqualTo(200);
    }

    // ---------- mất điện thoại ----------

    @Test
    void aLostPhone() {
        Person boss = new Person("ADMIN").turnOn();
        Person other = new Person("ADMIN").turnOn();
        String recovery = boss.recovery.get(3);
        assertThat(adminStatus(boss.login(recovery.toLowerCase().replace("-", "")).getBody())).isEqualTo(200);
        assertThat(boss.mails()).contains("Một mã dự phòng vừa được dùng");
        refused(boss.login(recovery), 422, "wrong-code"); // dùng một lần
        refused(boss.login(other.recovery.getFirst()), 422, "wrong-code");

        // Mất luôn mã dự phòng: admin khác gỡ
        String path = "/api/admin/users/" + boss.id + "/two-factor";
        refused(call(HttpMethod.DELETE, new Person("USER").session, path, null), 403, "admin-only");
        refused(call(HttpMethod.DELETE, other.session, "/api/admin/users/" + other.id + "/two-factor", null), 409, "own-account");
        assertThat(call(HttpMethod.GET, other.session, "/api/admin/users/" + boss.id, null).getBody()).containsEntry("twoFactor", true);
        assertThat(call(HttpMethod.DELETE, other.session, path, null).getBody()).containsEntry("twoFactor", false);
        assertThat(call(HttpMethod.DELETE, other.session, path, null).getStatusCode().value()).as("gọi lại").isEqualTo(200);
        assertThat(boss.mails()).filteredOn("Quản trị viên đã gỡ đăng nhập hai lớp"::equals).hasSize(1);
        assertEnded(boss.session);
        boss.session = boss.login(null).getBody();
        assertThat(adminStatus(boss.session)).as("vẫn phải cài lại").isEqualTo(403);
        assertThat(adminStatus(boss.turnOn().session)).isEqualTo(200);
    }
}
