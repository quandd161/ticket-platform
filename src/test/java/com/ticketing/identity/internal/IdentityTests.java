package com.ticketing.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

/** Chế độ thật: không tin X-User-Id của client. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = { "ticketing.identity.trust-user-header=false",
        "ticketing.identity.admin-email=Boss@example.com", "ticketing.identity.ended-sessions-refresh=1h" })
@SuppressWarnings({ "unchecked", "rawtypes" })
class IdentityTests {

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    Tokens tokens;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (req, res) -> { }).build();
    }

    private ResponseEntity<Map> auth(String action, String email, String password) {
        return http.post().uri("/api/auth/" + action).body(Map.of("email", email, "password", password)).retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> order(String authorization, String userHeader) {
        var req = http.get().uri("/api/orders/{o}", UUID.randomUUID());
        if (authorization != null) {
            req.header("Authorization", authorization);
        }
        if (userHeader != null) {
            req.header("X-User-Id", userHeader);
        }
        return req.retrieve().toEntity(Map.class);
    }

    private static void assertProblem(ResponseEntity<Map> res, int status, String type) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(status);
        assertThat(res.getBody().get("title")).isEqualTo(type);
    }

    @Test
    void registersLogsInAndUsesTheToken() {
        String email = "A" + System.nanoTime() + "@Example.com";
        var created = auth("register", email, "correct horse");
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertProblem(auth("register", email.toLowerCase(), "correct horse"), 409, "email-taken");
        var login = auth("login", email.toLowerCase(), "correct horse");
        assertThat(login.getBody().get("userId")).isEqualTo(created.getBody().get("userId"));
        assertThat(jdbc.sql("SELECT password_hash FROM user_account WHERE id = ?").param(created.getBody().get("userId"))
                .query(String.class).single()).startsWith("$2");
        assertProblem(order("Bearer " + login.getBody().get("accessToken"), null), 404, "not-found"); // đã qua xác thực

        assertProblem(auth("login", email, "wrong"), 401, "unauthenticated");
        assertProblem(auth("login", "nobody@example.com", "wrong"), 401, "unauthenticated");
        assertProblem(auth("register", "short@example.com", "1234567"), 400, "invalid-request");
        assertProblem(auth("register", "not-an-email", "correct horse"), 400, "invalid-request");
    }

    @Test
    void theShopPageOpensWithoutLoggingIn() {
        for (String path : new String[] { "/", "/app.js", "/api.js", "/ui.js", "/app.css", "/admin.html", "/admin.js", "/gate.html" }) {
            var res = http.get().uri(path).retrieve().toEntity(String.class);
            assertThat(res.getStatusCode().value()).as(path).isEqualTo(200);
            assertThat(res.getHeaders().getCacheControl()).as(path).isEqualTo("no-cache"); // bản mới có hiệu lực ngay
        }
    }

    @Test
    void clientCannotChooseItsUserId() {
        assertProblem(order(null, null), 401, "unauthenticated");
        assertProblem(order(null, "1"), 401, "unauthenticated");
        assertProblem(order("Basic abc", "1"), 401, "unauthenticated");
        String token = tokens.issue(new Tokens.Identity(7, "USER", true, 0)).accessToken();
        assertProblem(order("Bearer " + token.substring(0, token.length() - 4) + "AAAA", null), 401, "unauthenticated");
        assertProblem(order("Bearer eyJhbGciOiJub25lIn0.eyJzdWIiOiI3Iiwicm9sZSI6IkFETUlOIn0.", null), 401, "unauthenticated"); // alg=none

        // Token của user 7 kèm X-User-Id: 8 → vẫn là user 7.
        UUID order = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO orders (id, user_id, performance_id, hold_id, status, total_amount, idempotency_key, expires_at)
                VALUES (?, 8, 1, ?, 'RESERVED', 1, ?, now())""").params(order, UUID.randomUUID(), order.toString()).update();
        var res = http.get().uri("/api/orders/{o}", order).header("Authorization", "Bearer " + token).header("X-User-Id", "8")
                .retrieve().toEntity(Map.class);
        assertProblem(res, 404, "not-found");
    }

    @Test
    void adminApiNeedsAnAdmin() {
        String user = "Bearer " + tokens.issue(new Tokens.Identity(7, "USER", true, 0)).accessToken();
        String admin = "Bearer " + tokens.issue(new Tokens.Identity(8, "ADMIN", true, 0, null, true)).accessToken();
        for (String path : new String[] { "/api/admin/invariants/1", "/api/admin;x=1/invariants/1" }) {
            assertThat(http.get().uri(java.net.URI.create("http://localhost:" + port + path)).retrieve().toBodilessEntity()
                    .getStatusCode().value()).as(path).isIn(400, 401, 404);
        }
        assertProblem(http.get().uri("/api/admin/invariants/1").header("Authorization", user).retrieve().toEntity(Map.class), 403,
                "admin-only");
        assertThat(http.get().uri("/api/admin/invariants/1").header("Authorization", admin).retrieve().toEntity(Map.class)
                .getStatusCode().value()).isEqualTo(200);
        String gate = "Bearer " + tokens.issue(new Tokens.Identity(9, "GATE", true, 0)).accessToken();
        for (String path : new String[] { "/api/gate/performances/1/bundle", "/mock-mail/inbox?to=a@b.c" }) {
            assertProblem(http.get().uri(path).retrieve().toEntity(Map.class), 401, "unauthenticated");
            assertThat(http.get().uri(path).header("Authorization", user).retrieve().toEntity(Map.class).getStatusCode().value()).as(path).isEqualTo(403);
        }
        assertThat(http.get().uri("/api/gate/performances/1/bundle").header("Authorization", gate).retrieve().toEntity(Map.class)
                .getStatusCode().value()).isEqualTo(200);
        assertProblem(http.get().uri("/api/admin/invariants/1").header("Authorization", gate).retrieve().toEntity(Map.class), 403,
                "admin-only"); // mất máy quét không mất quyền admin
        assertThat(http.get().uri("/api/events").retrieve().toEntity(Map.class).getStatusCode().value()).isEqualTo(200); // công khai
        assertThat(Instant.now()).isBefore(tokens.issue(new Tokens.Identity(1, "USER", true, 0)).expiresAt());
    }

    // ---------- xác minh email ----------

    private ResponseEntity<Map> as(String token, String path, Object body) {
        var req = http.post().uri(path).header("Authorization", "Bearer " + token).header("Idempotency-Key", UUID.randomUUID().toString());
        return (body == null ? req : req.body(body)).retrieve().toEntity(Map.class);
    }

    private String code(Object userId) {
        return jdbc.sql("SELECT code FROM email_verification WHERE user_id = ?").param(userId).query(String.class).single();
    }

    private static String notThis(String code) {
        return "%06d".formatted((Integer.parseInt(code) + 1) % 1_000_000);
    }

    @Test
    void ticketsNeedAVerifiedEmail() {
        String email = "v" + System.nanoTime() + "@example.com";
        Map account = auth("register", email, "correct horse").getBody();
        assertThat(account).containsEntry("emailVerified", false);
        String token = (String) account.get("accessToken");
        for (String path : new String[] { "/api/performances/999999/holds", "/api/performances/999999/queue", "/api/sale-phases/999999/registration",
                "/api/transfers/" + UUID.randomUUID() + "/accept", "/api/resale/listings/" + UUID.randomUUID() + "/orders" }) {
            assertProblem(as(token, path, null), 403, "email-not-verified");
        }
        assertProblem(order("Bearer " + token, null), 404, "not-found"); // xem thì được

        String code = code(account.get("userId"));
        assertThat(jdbc.sql("SELECT subject FROM notification WHERE user_id = ?").param(account.get("userId")).query(String.class).list())
                .singleElement().asString().startsWith(code);
        assertProblem(as(token, "/api/auth/verify-email", Map.of("code", notThis(code))), 422, "wrong-code");
        assertProblem(as(token, "/api/auth/email-code", null), 429, "code-just-sent");
        var verified = as(token, "/api/auth/verify-email", Map.of("code", " " + code + " "));
        assertThat(verified.getBody()).containsEntry("emailVerified", true);
        assertThat(as(token, "/api/auth/verify-email", Map.of("code", "000000")).getStatusCode().value()).as("bấm lại").isEqualTo(200);
        assertThat(as(token, "/api/auth/email-code", null).getStatusCode().value()).isEqualTo(204);
        assertProblem(as((String) verified.getBody().get("accessToken"), "/api/transfers/" + UUID.randomUUID() + "/accept", null), 404, "not-found");
        assertProblem(as(token, "/api/transfers/" + UUID.randomUUID() + "/accept", null), 403, "email-not-verified"); // token cũ không tự đổi
        assertThat(auth("login", email, "correct horse").getBody()).containsEntry("emailVerified", true);
        assertProblem(http.post().uri("/api/transfers/{t}/accept", UUID.randomUUID()).retrieve().toEntity(Map.class), 401, "unauthenticated");
    }

    /** Mã đúng cũng vô dụng sau 5 lần đoán, kể cả khi đoán song song. */
    @Test
    void aCodeCannotBeGuessed() throws Exception {
        Map account = auth("register", "g" + System.nanoTime() + "@example.com", "correct horse").getBody();
        String token = (String) account.get("accessToken");
        String code = code(account.get("userId"));
        var answers = new ConcurrentLinkedQueue<Object>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) {
                pool.submit(() -> answers.add(as(token, "/api/auth/verify-email", Map.of("code", notThis(code))).getBody().get("title")));
            }
        }
        assertThat(answers).hasSize(40).filteredOn("wrong-code"::equals).hasSize(5);
        assertProblem(as(token, "/api/auth/verify-email", Map.of("code", code)), 410, "code-expired");

        jdbc.sql("UPDATE email_verification SET sent_at = sent_at - interval '2 minutes' WHERE user_id = ?").param(account.get("userId")).update();
        assertThat(as(token, "/api/auth/email-code", null).getStatusCode().value()).isEqualTo(204);
        jdbc.sql("UPDATE email_verification SET expires_at = now() WHERE user_id = ?").param(account.get("userId")).update();
        assertProblem(as(token, "/api/auth/verify-email", Map.of("code", code(account.get("userId")))), 410, "code-expired");
    }

    /** Kẻ khác đăng ký trước bằng email của mình: chủ thật vẫn đăng ký được khi mã của kẻ đó hết hạn, và không ai vào chung tài khoản với ai. */
    @Test
    void anUnverifiedAccountDoesNotKeepSomeoneElsesEmail() {
        String email = "owner" + System.nanoTime() + "@example.com";
        Map squatter = auth("register", email, "squatter-pass").getBody();
        assertProblem(auth("register", email, "correct horse"), 409, "email-taken");
        jdbc.sql("UPDATE email_verification SET expires_at = now() WHERE user_id = ?").param(squatter.get("userId")).update();
        Map owner = auth("register", email, "correct horse").getBody();
        assertThat(owner.get("userId")).isNotNull().isNotEqualTo(squatter.get("userId"));
        assertProblem(auth("login", email, "squatter-pass"), 401, "unauthenticated");
        assertProblem(as((String) squatter.get("accessToken"), "/api/auth/email-code", null), 401, "unauthenticated");

        as((String) owner.get("accessToken"), "/api/auth/verify-email", Map.of("code", code(owner.get("userId"))));
        assertProblem(auth("register", email, "another-pass"), 409, "email-taken");
    }

    // ---------- mật khẩu, thu hồi token, quyền ----------

    /** @return phiên đã xác minh email */
    private Map member(String email) {
        jdbc.sql("DELETE FROM user_account WHERE email = lower(?)").param(email).update();
        Map account = auth("register", email, "correct horse").getBody();
        return as((String) account.get("accessToken"), "/api/auth/verify-email", Map.of("code", code(account.get("userId")))).getBody();
    }

    private static String token(Map session) {
        return (String) session.get("accessToken");
    }

    private void assertEnded(Map session) {
        assertProblem(order("Bearer " + token(session), null), 401, "unauthenticated");
    }

    private void assertAlive(Map session) {
        assertProblem(order("Bearer " + token(session), null), 404, "not-found");
    }

    private ResponseEntity<Map> post(String path, Object body) {
        return http.post().uri(path).body(body).retrieve().toEntity(Map.class);
    }

    @Test
    void changingThePasswordEndsEveryOtherSession() {
        String email = "c" + System.nanoTime() + "@example.com";
        Map phone = member(email);
        Map laptop = auth("login", email, "correct horse").getBody();
        assertProblem(as(token(laptop), "/api/auth/change-password", Map.of("currentPassword", "nope", "newPassword", "battery staple")), 422, "wrong-password");
        assertProblem(as(token(laptop), "/api/auth/change-password", Map.of("currentPassword", "correct horse", "newPassword", "short")), 400, "invalid-request");
        assertAlive(phone);
        Map fresh = as(token(laptop), "/api/auth/change-password", Map.of("currentPassword", "correct horse", "newPassword", "battery staple")).getBody();
        assertThat(fresh).containsEntry("emailVerified", true);
        assertEnded(phone);
        assertEnded(laptop);
        assertAlive(fresh);
        assertProblem(auth("login", email, "correct horse"), 401, "unauthenticated");
        assertAlive(auth("login", email, "battery staple").getBody());
        assertThat(mails(fresh)).contains("Mật khẩu đã được đổi");

        assertThat(as(token(fresh), "/api/auth/logout-everywhere", null).getStatusCode().value()).isEqualTo(204);
        assertEnded(fresh);
    }

    private List<String> mails(Map session) {
        return jdbc.sql("SELECT subject FROM notification WHERE user_id = ? ORDER BY id").param(session.get("userId")).query(String.class).list();
    }

    private String resetCode(Object userId) {
        return jdbc.sql("SELECT code FROM password_reset WHERE user_id = ?").param(userId).query(String.class).single();
    }

    @Test
    void aForgottenPasswordIsResetWithTheMailedCode() {
        String email = "f" + System.nanoTime() + "@example.com";
        Map account = auth("register", email, "correct horse").getBody(); // chưa xác minh email
        assertThat(post("/api/auth/forgot-password", Map.of("email", "nobody-" + email)).getStatusCode().value()).as("không lộ email nào có tài khoản").isEqualTo(204);
        for (int i = 0; i < 2; i++) {
            assertThat(post("/api/auth/forgot-password", Map.of("email", email.toUpperCase())).getStatusCode().value()).isEqualTo(204);
        }
        assertThat(mails(account)).filteredOn("Đặt lại mật khẩu"::equals).as("một phút một thư").hasSize(1);
        String code = resetCode(account.get("userId"));
        jdbc.sql("UPDATE password_reset SET sent_at = sent_at - interval '2 minutes' WHERE user_id = ?").param(account.get("userId")).update();
        post("/api/auth/forgot-password", Map.of("email", email));
        assertThat(mails(account)).filteredOn("Đặt lại mật khẩu"::equals).hasSize(2);
        assertThat(resetCode(account.get("userId"))).as("người khác xin lại không làm hỏng mã đang cầm").isEqualTo(code);

        assertProblem(post("/api/auth/reset-password", Map.of("email", email, "code", "AAAAAAAAAA", "password", "battery staple")), 422, "wrong-code");
        assertProblem(post("/api/auth/reset-password", Map.of("email", "x" + email, "code", code, "password", "battery staple")), 422, "wrong-code");
        String typed = code.substring(0, 5).toLowerCase() + " - " + code.substring(5);
        Map session = post("/api/auth/reset-password", Map.of("email", email, "code", typed, "password", "battery staple")).getBody();
        assertThat(session).as("mã đến từ hộp thư").containsEntry("emailVerified", true);
        assertAlive(session);
        assertEnded(account);
        assertAlive(auth("login", email, "battery staple").getBody());
        assertProblem(post("/api/auth/reset-password", Map.of("email", email, "code", code, "password", "third password")), 422, "wrong-code"); // dùng một lần

        jdbc.sql("DELETE FROM password_reset").update();
        post("/api/auth/forgot-password", Map.of("email", email));
        jdbc.sql("UPDATE password_reset SET expires_at = now(), sent_at = sent_at - interval '1 hour'").update();
        String old = resetCode(account.get("userId"));
        assertProblem(post("/api/auth/reset-password", Map.of("email", email, "code", old, "password", "third password")), 422, "wrong-code");
        post("/api/auth/forgot-password", Map.of("email", email));
        assertThat(resetCode(account.get("userId"))).as("mã hết hạn thì có mã mới").isNotEqualTo(old);
    }

    private ResponseEntity<Map> admin(HttpMethod method, String path, Map by, Object body) {
        var req = http.method(method).uri("/api/admin/users" + path).header("Authorization", "Bearer " + token(by));
        return (body == null ? req : req.body(body)).retrieve().toEntity(Map.class);
    }

    /** Phiên của cùng người này, như thể vừa đăng nhập bằng cả mã thứ hai. */
    private Map withTwoFactor(Map session) {
        long id = ((Number) session.get("userId")).longValue();
        int generation = jdbc.sql("SELECT session_generation FROM user_account WHERE id = ?").param(id).query(Integer.class).single();
        return Map.of("userId", session.get("userId"), "role", session.get("role"), "accessToken",
                tokens.issue(new Tokens.Identity(id, (String) session.get("role"), true, generation, null, true)).accessToken());
    }

    /** Admin đầu tiên đến từ cấu hình; từ đó cấp quyền qua API, và quyền mới hay cũ đều có hiệu lực ngay. */
    @Test
    void theFirstAdminAppointsTheOthers() {
        jdbc.sql("DELETE FROM user_account WHERE email = 'boss@example.com'").update();
        Map unverified = auth("register", "boss@example.com", "correct horse").getBody();
        assertProblem(admin(HttpMethod.GET, "/1", unverified, null), 403, "admin-only"); // ai cũng gõ được email của sếp
        Map appointed = as(token(unverified), "/api/auth/verify-email", Map.of("code", code(unverified.get("userId")))).getBody();
        assertThat(appointed).containsEntry("role", "ADMIN");
        assertProblem(admin(HttpMethod.GET, "/1", appointed, null), 403, "two-factor-not-set-up"); // luồng cài đặt: TwoFactorTests
        Map boss = withTwoFactor(appointed);
        String email = "w" + System.nanoTime() + "@example.com";
        Map worker = member(email);
        Object id = worker.get("userId");
        assertProblem(admin(HttpMethod.PUT, "/" + id + "/role", worker, Map.of("role", "ADMIN")), 403, "admin-only");

        assertThat(admin(HttpMethod.GET, "?email=" + email.toUpperCase(), boss, null).getBody()).containsEntry("id", id).containsEntry("role", "USER");
        assertThat(admin(HttpMethod.PUT, "/" + id + "/role", boss, Map.of("role", "ADMIN")).getBody()).containsEntry("role", "ADMIN");
        assertEnded(worker);
        Map asAdmin = withTwoFactor(auth("login", email, "correct horse").getBody());
        assertThat(asAdmin).containsEntry("role", "ADMIN"); // trang mua vé dựa vào đây để hiện lối vào trang ban tổ chức
        assertThat(admin(HttpMethod.GET, "/" + id, asAdmin, null).getStatusCode().value()).isEqualTo(200);
        assertProblem(admin(HttpMethod.PUT, "/" + id + "/role", asAdmin, Map.of("role", "USER")), 409, "own-account");
        assertProblem(admin(HttpMethod.PUT, "/" + id + "/role", boss, Map.of("role", "KING")), 400, "invalid-request");
        assertProblem(admin(HttpMethod.PUT, "/5/role", boss, Map.of("role", "GATE")), 404, "not-found");
        admin(HttpMethod.PUT, "/" + id + "/role", boss, Map.of("role", "USER"));
        assertEnded(asAdmin);

        Map again = auth("login", email, "correct horse").getBody();
        assertThat(admin(HttpMethod.PUT, "/" + id + "/lock", boss, null).getBody()).containsEntry("locked", true);
        assertEnded(again);
        assertProblem(auth("login", email, "correct horse"), 403, "account-locked");
        assertProblem(auth("login", email, "wrong"), 401, "unauthenticated"); // chỉ chủ tài khoản mới biết nó bị khoá
        assertThat(admin(HttpMethod.DELETE, "/" + id + "/lock", boss, null).getBody()).containsEntry("locked", false);
        assertAlive(auth("login", email, "correct horse").getBody());
    }
}
