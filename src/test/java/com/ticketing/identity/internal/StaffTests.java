package com.ticketing.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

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

/** Ban tổ chức tự quản lý người và máy quét của mình (ADR-0033). Chuyện ban khác không đụng được vào: xem OrganizerAccessTests. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = { "ticketing.identity.trust-user-header=false",
        "ticketing.identity.admin-email=", "ticketing.identity.ended-sessions-refresh=1h" })
@SuppressWarnings({ "unchecked", "rawtypes" })
class StaffTests {

    private static final String PASSWORD = "correct horse";

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    AccountDirectory directory;
    @Autowired
    Tokens tokens;

    private RestClient http;
    private long org;
    private String orgName;
    private Map boss;
    private String root;

    @BeforeEach
    void anOrganizer() {
        http = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (req, res) -> { }).build();
        org = organizer("Staff " + System.nanoTime());
        orgName = jdbc.sql("SELECT name FROM organizer WHERE id = ?").param(org).query(String.class).single();
        boss = member("ORGANIZER", org);
        root = "/api/admin/organizers/" + org;
    }

    private long organizer(String name) {
        return jdbc.sql("INSERT INTO organizer (name) VALUES (?) RETURNING id").param(name).query(Long.class).single();
    }

    private static String email() {
        return "staff" + System.nanoTime() + "@example.com";
    }

    private Map register(String email) {
        return ok(call(HttpMethod.POST, null, "/api/auth/register", Map.of("email", email, "password", PASSWORD)));
    }

    /** Đã xác minh email, và là gì đó. */
    private Map member(String role, Long organizer) {
        String email = email();
        register(email);
        jdbc.sql("UPDATE user_account SET email_verified_at = now(), role = ?, organizer_id = ? WHERE email = ?").params(role, organizer, email).update();
        return login(email, PASSWORD);
    }

    private Map login(String email, String password) {
        return ok(call(HttpMethod.POST, null, "/api/auth/login", Map.of("email", email, "password", password)));
    }

    private String emailOf(Map session) {
        return jdbc.sql("SELECT email FROM user_account WHERE id = ?").param(session.get("userId")).query(String.class).single();
    }

    private ResponseEntity<Map> call(HttpMethod method, Map as, String path, Object body) {
        var req = http.method(method).uri(path);
        if (as != null) {
            req.header("Authorization", "Bearer " + as.get("accessToken"));
        }
        return (body == null ? req : req.body(body)).retrieve().toEntity(Map.class);
    }

    private static Map ok(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().is2xxSuccessful()).as("%s %s", res.getStatusCode(), res.getBody()).isTrue();
        return res.getBody();
    }

    private static void refused(ResponseEntity<Map> res, int status, String type) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(status);
        assertThat(res.getBody()).containsEntry("title", type);
    }

    private Map invite(Map by, String email, String role) {
        return ok(call(HttpMethod.POST, by, root + "/invites", Map.of("email", email, "role", role)));
    }

    private List<Map> invitesFor(Map person) {
        return (List<Map>) ok(call(HttpMethod.GET, person, "/api/auth/invites", null)).get("invites");
    }

    private ResponseEntity<Map> accept(Map person, Object invite) {
        return call(HttpMethod.POST, person, "/api/auth/invites/" + invite + "/accept", null);
    }

    private Map staff() {
        return ok(call(HttpMethod.GET, boss, root + "/staff", null));
    }

    private int ownStaffPage(Map session) {
        return call(HttpMethod.GET, session, root + "/staff", null).getStatusCode().value();
    }

    @Test
    void anInvitedPersonJoinsOnlyWhenTheyAccept() {
        Map person = member("USER", null);
        String email = emailOf(person);
        Map invite = invite(boss, " " + email.toUpperCase() + " ", "ORGANIZER");
        assertThat(jdbc.sql("SELECT subject FROM notification WHERE user_id = ?").param(person.get("userId")).query(String.class).list())
                .contains(orgName + " mời bạn cùng quản lý sự kiện");
        assertThat(ownStaffPage(login(email, PASSWORD))).as("chưa nhận lời thì chưa có quyền").isEqualTo(403);
        assertThat((List<Map>) staff().get("invites")).singleElement().satisfies(i -> assertThat(i).containsEntry("email", email).containsEntry("role", "ORGANIZER"));

        assertThat(invitesFor(person)).singleElement().satisfies(i -> assertThat(i).containsEntry("organizer", orgName).containsEntry("role", "ORGANIZER"));
        assertThat(invitesFor(member("USER", null))).isEmpty();
        refused(accept(member("USER", null), invite.get("id")), 410, "invite-gone"); // lời mời của người khác
        Map joined = ok(accept(person, invite.get("id")));
        assertThat(joined).containsEntry("role", "ORGANIZER").containsEntry("organizer", orgName).containsEntry("organizerId", (int) org);
        assertThat(ownStaffPage(joined)).isEqualTo(200);
        refused(call(HttpMethod.GET, person, "/api/tickets/mine", null), 401, "unauthenticated"); // token cũ mang quyền cũ
        refused(accept(joined, invite.get("id")), 410, "invite-gone");
        refused(call(HttpMethod.POST, boss, root + "/invites", Map.of("email", email, "role", "ORGANIZER")), 409, "already-member");
        assertThat((List<Map>) staff().get("members")).extracting(m -> m.get("email")).containsExactlyInAnyOrder(email, emailOf(boss));

        // Đổi việc cũng bằng lời mời
        Map demoted = ok(accept(joined, invite(boss, email, "GATE").get("id")));
        assertThat(demoted).containsEntry("role", "GATE");
        assertThat(ownStaffPage(demoted)).isEqualTo(403);
    }

    /** Người mời không biết được email nào đã có tài khoản; người đăng ký sau vẫn nhận được lời mời, khi đã chứng minh email là của mình. */
    @Test
    void anEmailWithoutAnAccountCanBeInvited() {
        String email = email();
        Map before = invite(boss, email, "GATE");
        assertThat(before.keySet()).isEqualTo(invite(boss, emailOf(member("USER", null)), "GATE").keySet());
        Map person = register(email);
        assertThat(invitesFor(person)).as("ai cũng gõ được email của người khác lúc đăng ký").isEmpty();
        refused(accept(person, before.get("id")), 403, "email-not-verified");
        jdbc.sql("UPDATE user_account SET email_verified_at = now() WHERE email = ?").param(email).update();
        person = login(email, PASSWORD);
        assertThat(ok(accept(person, invitesFor(person).getFirst().get("id")))).containsEntry("role", "GATE");
    }

    @Test
    void anInviteDiesWithItsReasons() {
        Map person = member("USER", null);
        String email = emailOf(person);
        // rút lại
        Object id = invite(boss, email, "GATE").get("id");
        ok(call(HttpMethod.DELETE, boss, root + "/invites/" + id, null));
        refused(accept(person, id), 410, "invite-gone");
        // từ chối; người khác không từ chối hộ được
        id = invite(boss, email, "GATE").get("id");
        ok(call(HttpMethod.DELETE, member("USER", null), "/api/auth/invites/" + id, null));
        assertThat(invitesFor(person)).hasSize(1);
        ok(call(HttpMethod.DELETE, person, "/api/auth/invites/" + id, null));
        assertThat(invitesFor(person)).isEmpty();
        // hết hạn, rồi được mời lại
        id = invite(boss, email, "GATE").get("id");
        jdbc.sql("UPDATE staff_invite SET expires_at = now() WHERE id = ?").param(id).update();
        assertThat(invitesFor(person)).isEmpty();
        refused(accept(person, id), 410, "invite-gone");
        invite(boss, email, "GATE");
        assertThat(invitesFor(person)).hasSize(1);
        // người mời bị cho nghỉ: họ không cài được người của mình vào trước khi đi
        Map leaving = member("ORGANIZER", org);
        id = invite(leaving, email, "ORGANIZER").get("id");
        ok(call(HttpMethod.DELETE, boss, root + "/staff/" + leaving.get("userId"), null));
        assertThat(invitesFor(person)).isEmpty();
        assertThat((List<Map>) staff().get("invites")).isEmpty();
        refused(accept(person, id), 410, "invite-gone");
    }

    @Test
    void acceptingNeverCostsSomeoneTheirOtherJob() {
        long elsewhere = organizer("Elsewhere " + System.nanoTime());
        for (Map busy : List.of(member("ORGANIZER", elsewhere), member("GATE", elsewhere), member("GATE", null))) {
            Object id = invite(boss, emailOf(busy), "GATE").get("id");
            refused(accept(busy, id), 409, "already-staff");
            assertThat(call(HttpMethod.GET, busy, "/api/tickets/mine", null).getStatusCode().value()).as("phiên vẫn sống").isEqualTo(200);
            assertThat(invitesFor(busy)).as("lời mời vẫn còn").hasSize(1);
        }
    }

    @Test
    void someoneWhoIsRemovedIsABuyerAgain() {
        Map person = member("GATE", org);
        refused(call(HttpMethod.DELETE, boss, root + "/staff/" + boss.get("userId"), null), 409, "own-account");
        ok(call(HttpMethod.DELETE, boss, root + "/staff/" + person.get("userId"), null));
        refused(call(HttpMethod.GET, person, "/api/tickets/mine", null), 401, "unauthenticated");
        Map after = login(emailOf(person), PASSWORD);
        assertThat(after).containsEntry("role", "USER").doesNotContainKey("organizerId");
        ok(call(HttpMethod.DELETE, boss, root + "/staff/" + person.get("userId"), null)); // gọi lại
        assertThat(call(HttpMethod.GET, after, "/api/tickets/mine", null).getStatusCode().value()).isEqualTo(200);

        // Người của ban khác thì không đụng được, dù gọi qua ban của mình
        Map stranger = member("ORGANIZER", organizer("Other " + System.nanoTime()));
        ok(call(HttpMethod.DELETE, boss, root + "/staff/" + stranger.get("userId"), null));
        assertThat(login(emailOf(stranger), PASSWORD)).containsEntry("role", "ORGANIZER");
        assertThat(call(HttpMethod.GET, stranger, "/api/tickets/mine", null).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void aScannerScansAndNothingElse() {
        Map made = ok(call(HttpMethod.POST, boss, root + "/scanners", Map.of("name", " Cổng A ")));
        assertThat(made).containsEntry("name", "Cổng A");
        String login = (String) made.get("login");
        assertThat((List<Map>) staff().get("scanners")).singleElement().satisfies(s -> assertThat(s).containsEntry("login", login).doesNotContainKey("password"));
        assertThat((List<Map>) staff().get("members")).hasSize(1);

        Map scanner = login(login, (String) made.get("password"));
        assertThat(scanner).containsEntry("role", "GATE").containsEntry("organizerId", (int) org);
        long event = jdbc.sql("INSERT INTO event (name, organizer, status, organizer_id) VALUES ('Gate', 'x', 'PUBLISHED', ?) RETURNING id").param(org).query(Long.class).single();
        long venue = jdbc.sql("INSERT INTO venue (name, city) VALUES ('Hall', 'HN') RETURNING id").query(Long.class).single();
        long show = jdbc.sql("INSERT INTO performance (event_id, venue_id, starts_at, status) VALUES (?, ?, now() + interval '1 day', 'ON_SALE') RETURNING id")
                .params(event, venue).query(Long.class).single();
        ok(call(HttpMethod.GET, scanner, "/api/gate/performances/" + show + "/bundle", null));
        jdbc.sql("UPDATE event SET organizer_id = NULL WHERE id = ?").param(event).update();
        refused(call(HttpMethod.GET, scanner, "/api/gate/performances/" + show + "/bundle", null), 403, "not-your-event");
        assertThat(ownStaffPage(scanner)).isEqualTo(403);
        refused(call(HttpMethod.POST, scanner, "/api/performances/" + show + "/holds", null), 403, "email-not-verified"); // nhặt được máy cũng không lấy được vé
        long id = ((Number) made.get("userId")).longValue();
        assertThat(directory.emails(List.of(id)).emails()).as("không có hộp thư để gửi tới").isEmpty();

        ok(call(HttpMethod.DELETE, boss, root + "/staff/" + id, null));
        refused(call(HttpMethod.GET, scanner, "/api/gate/performances/" + show + "/bundle", null), 401, "unauthenticated");
        refused(call(HttpMethod.POST, null, "/api/auth/login", Map.of("email", login, "password", made.get("password"))), 403, "account-locked");
        assertThat((List<Map>) staff().get("scanners")).isEmpty();
    }

    @Test
    void anAdminDoesItForAnyOrganizer() {
        Map admin = Map.of("accessToken", tokens.issue(new Tokens.Identity(((Number) member("ADMIN", null).get("userId")).longValue(), "ADMIN", true, 0, null, true)).accessToken());
        Map person = member("USER", null);
        assertThat(ok(accept(person, invite(admin, emailOf(person), "ORGANIZER").get("id")))).containsEntry("organizerId", (int) org);
        refused(call(HttpMethod.GET, admin, "/api/admin/organizers/999999999/staff", null), 404, "not-found");
        refused(call(HttpMethod.POST, admin, root + "/invites", Map.of("email", "a@b.co", "role", "ADMIN")), 400, "invalid-request"); // không ai mời được admin
        refused(call(HttpMethod.POST, admin, root + "/invites", Map.of("email", "nope", "role", "GATE")), 400, "invalid-request");
        refused(call(HttpMethod.POST, admin, root + "/scanners", Map.of("name", " ")), 400, "invalid-request");
    }
}
