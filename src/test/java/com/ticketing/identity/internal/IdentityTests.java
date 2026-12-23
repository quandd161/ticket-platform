package com.ticketing.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.ticketing.TestcontainersConfiguration;

/** Chế độ thật: không tin X-User-Id của client. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "ticketing.identity.trust-user-header=false")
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
    void clientCannotChooseItsUserId() {
        assertProblem(order(null, null), 401, "unauthenticated");
        assertProblem(order(null, "1"), 401, "unauthenticated");
        assertProblem(order("Basic abc", "1"), 401, "unauthenticated");
        String token = tokens.issue(new Tokens.Identity(7, "USER")).accessToken();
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
        String user = "Bearer " + tokens.issue(new Tokens.Identity(7, "USER")).accessToken();
        String admin = "Bearer " + tokens.issue(new Tokens.Identity(8, "ADMIN")).accessToken();
        for (String path : new String[] { "/api/admin/invariants/1", "/api/admin;x=1/invariants/1" }) {
            assertThat(http.get().uri(java.net.URI.create("http://localhost:" + port + path)).retrieve().toBodilessEntity()
                    .getStatusCode().value()).as(path).isIn(400, 401, 404);
        }
        assertProblem(http.get().uri("/api/admin/invariants/1").header("Authorization", user).retrieve().toEntity(Map.class), 403,
                "admin-only");
        assertThat(http.get().uri("/api/admin/invariants/1").header("Authorization", admin).retrieve().toEntity(Map.class)
                .getStatusCode().value()).isEqualTo(200);
        String gate = "Bearer " + tokens.issue(new Tokens.Identity(9, "GATE")).accessToken();
        for (String path : new String[] { "/api/gate/performances/1/bundle", "/mock-mail/inbox?to=a@b.c" }) {
            assertProblem(http.get().uri(path).retrieve().toEntity(Map.class), 401, "unauthenticated");
            assertThat(http.get().uri(path).header("Authorization", user).retrieve().toEntity(Map.class).getStatusCode().value()).as(path).isEqualTo(403);
        }
        assertThat(http.get().uri("/api/gate/performances/1/bundle").header("Authorization", gate).retrieve().toEntity(Map.class)
                .getStatusCode().value()).isEqualTo(200);
        assertProblem(http.get().uri("/api/admin/invariants/1").header("Authorization", gate).retrieve().toEntity(Map.class), 403,
                "admin-only"); // mất máy quét không mất quyền admin
        assertThat(http.get().uri("/api/events").retrieve().toEntity(Map.class).getStatusCode().value()).isEqualTo(200); // công khai
        assertThat(Instant.now()).isBefore(tokens.issue(new Tokens.Identity(1, "USER")).expiresAt());
    }
}
