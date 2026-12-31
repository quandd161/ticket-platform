package com.ticketing.changes.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.resale.ResaleApi;

/** Chiến lược mặc định, cộng những trường hợp không phụ thuộc cách trừ kho: chợ bán lại, lỗi giữa chừng, luật ai được làm gì. */
@SuppressWarnings({ "rawtypes", "unchecked" })
class PostgresShowChangeTests extends ShowChangeFlowTests {

    @Autowired
    ApplicationContext context;

    /** Làm hỏng một câu ghi ngay trong DB: job nền chạy song song nên không stub bean được. Trả về việc sửa lại. */
    private Runnable broken(String table, String event, String condition) {
        jdbc.sql("CREATE OR REPLACE FUNCTION broken() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'broken on purpose'; END $$").update();
        jdbc.sql("CREATE TRIGGER broken BEFORE %s ON %s FOR EACH ROW WHEN (%s) EXECUTE FUNCTION broken()".formatted(event, table, condition)).update();
        return () -> jdbc.sql("DROP TRIGGER IF EXISTS broken ON " + table).update();
    }

    private void startsAt(Instant at) {
        jdbc.sql("UPDATE performance SET starts_at = ? WHERE id = ?").params(java.sql.Timestamp.from(at), perf).update();
    }

    private Instant startsAt() {
        return jdbc.sql("SELECT starts_at FROM performance WHERE id = ?").param(perf).query(java.sql.Timestamp.class).single().toInstant();
    }

    // ---------- chợ bán lại ----------

    /** Vé qua hai lần đổi chủ: mỗi người nhận lại đúng số tiền mình đã trả, và không ai được trả tiền bán vé nữa. */
    @Test
    void everyOwnerInTheChainIsRefunded() {
        var mine = tickets(ALICE, 3);
        UUID first = reserved(listed(mine.get(0), ALICE, PRICE), BOB);
        UUID bobs = purchase(first, BOB);
        UUID second = reserved(listed(bobs, BOB, PRICE - 1_000), CAROL);
        UUID carols = purchase(second, CAROL);
        UUID open = listed(mine.get(1), ALICE, PRICE);
        UUID unpaid = reserved(listed(mine.get(2), ALICE, PRICE), CAROL);

        ok(cancelShow());
        awaitChangesDone();
        await("all money sent back", () -> kept(first) == 0 && kept(second) == 0 && kept(orderOf(mine.get(0))) == 0);
        assertThat(List.of(resaleOrder(first, BOB).get("status"), resaleOrder(second, CAROL).get("status"), resaleOrder(unpaid, CAROL).get("status")))
                .containsExactly("REFUNDED", "REFUNDED", "CANCELLED");
        assertThat(ticket(carols, CAROL)).containsEntry("status", "VOID");
        assertThat(List.of(payoutStatus(first), payoutStatus(second))).containsOnly("CANCELLED");
        assertThat(jdbc.sql("SELECT status FROM resale_listing WHERE id = ?").param(open).query(String.class).single()).isEqualTo("CANCELLED");
        assertThat(jdbc.sql("SELECT count(*) FROM mock_gateway_payout WHERE merchant_ref IN (?, ?)").params(first, second).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT body FROM notification WHERE dedup_key = ?").param("resale-payout-cancelled:" + first).query(String.class).single())
                .contains("không được chuyển nữa");
        assertThat(jdbc.sql("SELECT user_id FROM refund r JOIN payment p ON p.id = r.payment_id WHERE p.order_id = ?").param(second).query(Long.class).single())
                .isEqualTo(CAROL);
        awaitInvariants();
    }

    /** Người mua lại đang trả tiền đúng lúc huỷ: tiền về trước hay sau đều được hoàn. */
    @Test
    void cancellingWhileTicketsChangeHands() throws Exception {
        var mine = tickets(ALICE, 4);
        mine = new java.util.ArrayList<>(mine);
        mine.addAll(tickets(BOB, 4));
        var trades = new java.util.ArrayList<UUID>();
        var pages = new java.util.ArrayList<Map>();
        for (int i = 0; i < 8; i++) {
            trades.add(reserved(listed(mine.get(i), i < 4 ? ALICE : BOB, PRICE), 7000 + i));
            pages.add(resalePayment(trades.get(i), 7000 + i));
        }
        concurrently(i -> {
            sleep(i * 8L);
            if (i == 4) {
                ok(cancelShow());
            }
            pay(pages.get(i));
            return null;
        }, 8);
        awaitChangesDone();
        var orders = List.of(orderOf(mine.get(0)), orderOf(mine.get(4)));
        await("all money sent back", () -> trades.stream().allMatch(t -> kept(t) == 0) && orders.stream().allMatch(o -> kept(o) == 0));
        awaitInvariants();
    }

    /** Vé đang đổi chủ, chưa commit, đúng lúc đơn gốc được hoàn: câu thu hồi theo đơn chờ vé cũ rồi bỏ qua nó, và không thấy vé mới. */
    @Test
    void aTicketReissuedDuringTheRefundIsRevokedToo() {
        UUID old = tickets(ALICE, 1).getFirst();
        UUID fresh = UUID.randomUUID();
        var outside = new TransactionTemplate(tx.getTransactionManager()); // trong một transaction, pg_stat_activity là ảnh chụp đứng yên
        outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        tx.executeWithoutResult(s -> {
            jdbc.sql("UPDATE ticket SET status = 'REISSUED' WHERE id = ?").param(old).update();
            jdbc.sql("""
                    INSERT INTO ticket (id, order_id, order_item_id, serial, user_id, performance_id, price_zone_id, qr, replaces)
                    SELECT ?, order_id, order_item_id, serial, ?, performance_id, price_zone_id, qr, id FROM ticket WHERE id = ?""").params(fresh, BOB, old).update();
            ok(cancelShow());
            await("the refund waits for this ticket", () -> outside.execute(o -> jdbc.sql("""
                    SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE 'UPDATE ticket%'""").query(Integer.class).single()) > 0);
        });
        awaitChangesDone();
        assertThat(ticket(fresh, BOB)).containsEntry("status", "VOID");
    }

    @Test
    void aTicketIsEitherReturnedOrSold() throws Exception {
        returnsOpen(0);
        for (int round = 0; round < 8; round++) {
            long seller = 7100 + round;
            long buyer = 7200 + round;
            UUID ticket = tickets(seller, 1).getFirst();
            UUID trade = reserved(listed(ticket, seller, PRICE), buyer);
            assertProblem(giveBack(ticket, seller), 409, "ticket-being-sold");
            Map page = resalePayment(trade, buyer);
            expiredTrade(trade);
            int lead = round;
            int[] answer = new int[1];
            concurrently(i -> { // vừa hết hạn giữ chỗ: hoặc người mua kịp trả, hoặc người bán kịp trả vé
                if (i == 0) {
                    sleep(lead * 2L);
                    pay(page);
                } else {
                    answer[0] = giveBack(ticket, seller).getStatusCode().value();
                }
                return null;
            }, 2);
            await("trade decided", () -> !List.of("RESERVED", "PAYING").contains(resaleOrder(trade, buyer).get("status")));
            boolean sold = resaleOrder(trade, buyer).get("status").equals("PAID");
            if (sold) {
                assertThat(answer[0]).isEqualTo(409);
            } else if (answer[0] == 409) { // hỏi trước khi chỗ giữ được thu hồi, rồi tiền lại về sau đó: chưa ai được gì, trả lại lần nữa là được
                ok(giveBack(ticket, seller));
            }
            await("one of them has the money back", () -> kept(sold ? trade : orderOf(ticket)) == (sold ? PRICE : 0) && kept(sold ? orderOf(ticket) : trade) == (sold ? PRICE : 0));
        }
        awaitInvariants();
    }

    private void expiredTrade(UUID trade) {
        jdbc.sql("UPDATE resale_order SET expires_at = now() - interval '10 minutes' WHERE id = ?").param(trade).update();
    }

    /** Suất diễn dời thì tiền bán vé cũng chờ theo, kể cả khi job trả tiền chạy trước job dời. */
    @Test
    void sellersWaitForTheNewDate() {
        UUID trade = reserved(listed(tickets(ALICE, 1).getFirst(), ALICE, PRICE), BOB);
        purchase(trade, BOB);
        startsAt(Instant.now().plus(Duration.ofDays(20)));
        jdbc.sql("UPDATE resale_payout SET due_at = now() WHERE order_id = ?").param(trade).update();
        sleep(1_000);
        assertThat(payoutStatus(trade)).isEqualTo("PENDING");
        startsAt(Instant.now().minus(Duration.ofHours(25)));
        jdbc.sql("UPDATE resale_payout SET due_at = now() WHERE order_id = ?").param(trade).update();
        await("seller paid", () -> payoutStatus(trade).equals("PAID"));
    }

    // ---------- lỗi giữa chừng ----------

    /** Một đơn hỏng không giữ tiền của những người khác lại, và được làm lại khi hết hỏng. */
    @Test
    void oneBrokenOrderDoesNotBlockTheOthers() {
        UUID broken = bought(hold(ALICE, 1), ALICE, null);
        UUID fine = bought(hold(BOB, 1), BOB, null);
        Runnable repair = broken("ticket", "UPDATE", "NEW.order_id = '" + broken + "'");
        ok(cancelShow());
        await("the other one is refunded", () -> kept(fine) == 0);
        sleep(1_300);
        assertThat(statusOf(broken)).isEqualTo("TICKET_ISSUED");
        assertThat(kept(broken)).as("transaction hỏng thì không có lệnh hoàn").isEqualTo(PRICE);
        assertThat(changes().getFirst().get("doneAt")).isNull();
        repair.run();
        awaitChangesDone();
        await("refunded in the end", () -> kept(broken) == 0);
        awaitInvariants();
    }

    /** App chết giữa hai transaction: tiền đã hoàn, vé chưa về kho. */
    @Test
    void anInterruptedReturnIsFinishedLater() {
        returnsOpen(0);
        UUID mine = tickets(ALICE, 1).getFirst();
        Runnable repair = broken("returned_ticket", "INSERT", "NEW.ticket_id = '" + mine + "'");
        ok(giveBack(mine, ALICE));
        assertThat(jdbc.sql("SELECT restocked_at IS NULL FROM ticket_return WHERE ticket_id = ?").param(mine).query(Boolean.class).single()).isTrue();
        assertThat(report()).containsEntry("ok", false).containsEntry("changeMismatches", 1);
        repair.run();
        sleep(500);
        assertThat(jdbc.sql("SELECT restocked_at IS NULL FROM ticket_return WHERE ticket_id = ?").param(mine).query(Boolean.class).single())
                .as("lượt còn mới thì để request tự làm").isTrue();
        jdbc.sql("UPDATE ticket_return SET created_at = created_at - interval '1 minute' WHERE ticket_id = ?").param(mine).update();
        awaitConsistent(CAPACITY);
        awaitInvariants();
    }

    // ---------- tiền từng phần ----------

    @Test
    void refundsAreSentOnceEvenWhenTheGatewayFails() {
        returnsOpen(0);
        gateway(0.6, 0);
        UUID order = null;
        for (int i = 0; i < 20 && order == null; i++) { // cổng lỗi cả lúc mở giao dịch
            UUID id = checkedOut(hold(8000 + i, 2), 8000 + i, null);
            var page = post("/api/orders/" + id + "/payments", 8000 + i, null);
            if (page.getStatusCode().is2xxSuccessful()) {
                pay(page.getBody());
                order = id;
            }
        }
        UUID paid = order;
        await("tickets issued", () -> statusOf(paid).equals("TICKET_ISSUED"));
        long user = jdbc.sql("SELECT user_id FROM orders WHERE id = ?").param(paid).query(Long.class).single();
        ok(giveBack(ticketsOf(paid, user).get(0), user));
        await("one ticket refunded", () -> kept(paid) == PRICE);
        ok(giveBack(ticketsOf(paid, user).get(1), user));
        await("both refunded", () -> kept(paid) == 0);
        await("recorded", () -> jdbc.sql("SELECT status FROM payment WHERE order_id = ?").param(paid).query(String.class).single().equals("REFUNDED"));
        awaitInvariants();
    }

    @Test
    void freeTicketsAreReturnedWithoutMoney() {
        returnsOpen(0);
        gateway(1, 0); // cổng chết cũng không sao: không có tiền nào phải thu
        UUID order = bought(hold(ALICE, 2), ALICE, voucher(100));
        assertThat(jdbc.sql("SELECT count(*) FROM mock_gateway_payment g JOIN payment p ON p.id = g.merchant_ref WHERE p.order_id = ?").param(order)
                .query(Integer.class).single()).isZero();
        assertThat(ok(giveBack(ticketsOf(order, ALICE).get(0), ALICE))).containsEntry("amount", 0).containsEntry("status", "SENT");
        assertThat(jdbc.sql("SELECT count(*) FROM refund").query(Integer.class).single()).isEqualTo(
                jdbc.sql("SELECT count(*) FROM refund r JOIN payment p ON p.id = r.payment_id WHERE p.order_id <> ?").param(order).query(Integer.class).single());
        awaitConsistent(CAPACITY - 1);
        awaitInvariants();
    }

    // ---------- ai được làm gì, lúc nào ----------

    @Test
    void usedAndRevokedTicketsCannotBeReturned() {
        returnsOpen(0);
        var mine = tickets(ALICE, 3);
        assertThat(scan(ticket(mine.get(0), ALICE).get("qr"))).isEqualTo("ACCEPTED");
        assertProblem(giveBack(mine.get(0), ALICE), 409, "ticket-not-usable");
        ok(http.post().uri("/api/admin/tickets/" + mine.get(1) + "/revoke").retrieve().toEntity(Map.class));
        assertProblem(giveBack(mine.get(1), ALICE), 409, "ticket-not-usable");
        assertThat(kept(orderOf(mine.get(0)))).isEqualTo(PRICE * 3);
        ok(window(Instant.now().minusSeconds(1), 0)); // đóng lại
        assertProblem(giveBack(mine.get(2), ALICE), 409, "returns-closed");
        assertThat(get("/api/tickets/" + mine.get(2) + "/refund", ALICE).getStatusCode().value()).isEqualTo(404);
        awaitInvariants();
    }

    @Test
    void badRequestsChangeNothing() {
        String base = "/api/admin/performances/" + perf;
        Instant soon = Instant.now().plus(Duration.ofHours(23));
        Instant later = Instant.now().plus(Duration.ofDays(3));
        Instant old = startsAt();
        assertThat(get("/api/performances/" + perf + "/refund-window", ALICE).getStatusCode().value()).isEqualTo(404);
        for (String reason : List.of(" ", "x".repeat(501))) {
            assertThat(post(base + "/cancel", ADMIN, Map.of("reason", reason)).getStatusCode().is4xxClientError()).isTrue();
            assertThat(post(base + "/reschedule", ADMIN, Map.of("reason", reason, "startsAt", later.toString())).getStatusCode().is4xxClientError()).isTrue();
        }
        assertThat(post(base + "/reschedule", ADMIN, Map.of("reason", "x")).getStatusCode().is4xxClientError()).isTrue();
        assertThat(reschedule(soon, null).getStatusCode().is4xxClientError()).isTrue();
        assertThat(reschedule(later, Instant.now().minusSeconds(1)).getStatusCode().is4xxClientError()).isTrue();
        assertThat(window(old.minus(Duration.ofHours(2)).plusSeconds(1), 0).getStatusCode().is4xxClientError()).isTrue();
        assertThat(window(Instant.now().plusSeconds(60), 101).getStatusCode().is4xxClientError()).isTrue();
        assertThat(window(Instant.now().plusSeconds(60), -1).getStatusCode().is4xxClientError()).isTrue();
        assertThat(post("/api/admin/performances/999999999/cancel", ADMIN, Map.of("reason", "x")).getStatusCode().value()).isEqualTo(404);
        assertThat(startsAt()).isEqualTo(old);
        assertThat(changes()).isEmpty();
        ok(window(old.minus(Duration.ofHours(2)), 100));
        hold(ALICE, 1);
    }

    @Test
    void theClockDecidesWhatIsStillPossible() {
        startsAt(Instant.now().minus(Duration.ofMinutes(5)));
        assertProblem(reschedule(Instant.now().plus(Duration.ofDays(3)), null), 409, "performance-started");
        startsAt(Instant.now().minus(Duration.ofHours(12)).minusSeconds(5));
        assertProblem(cancelShow(), 409, "performance-over");
        startsAt(Instant.now().minus(Duration.ofHours(12)).plusSeconds(60)); // mưa bão giữa buổi diễn
        ok(cancelShow());
        awaitChangesDone();
    }

    @Test
    void sellerPayoutsMustWaitLongerThanCancellationIsPossible() {
        var resale = mock(ResaleApi.class);
        when(resale.payoutDelay()).thenReturn(Duration.ofHours(12));
        var props = new ChangesProperties(Duration.ofHours(12), null, null, null, null, null, null, 1);
        assertThatThrownBy(() -> new ShowChangeService(null, null, null, null, resale, props, null, null)).hasMessageContaining("payout-delay");
    }

    /** Dời hai lần liền: chỉ giờ cuối cùng được báo. Cửa sổ trả vé không bao giờ dài quá giờ diễn. */
    @Test
    void onlyTheLastDateIsAnnounced() {
        tickets(ALICE, 1);
        Instant first = Instant.now().plus(Duration.ofDays(10)).truncatedTo(ChronoUnit.SECONDS);
        Instant last = Instant.now().plus(Duration.ofDays(5)).truncatedTo(ChronoUnit.SECONDS);
        Runnable repair = broken("notification", "INSERT", "NEW.dedup_key LIKE 'moved:%'"); // giữ lần báo đầu lại
        ok(reschedule(first, null));
        assertProblem(reschedule(first, null), 409, "same-time");
        ok(reschedule(last, last.plusSeconds(1)));
        await("the first change is dropped", () -> changes().getFirst().get("doneAt") != null);
        repair.run();
        awaitChangesDone();
        assertThat(jdbc.sql("SELECT body FROM notification WHERE user_id = ? AND subject LIKE 'Suất diễn đổi giờ%'").param(ALICE).query(String.class).list())
                .singleElement().satisfies(b -> assertThat(b).contains("Đổi sân").contains("trả vé"));
        assertThat(Instant.parse((String) get("/api/performances/" + perf + "/refund-window", ALICE).getBody().get("closesAt")))
                .isEqualTo(last.minus(Duration.ofHours(2)));
        ok(cancelShow());
        awaitChangesDone();
        awaitInvariants();
    }

    /** Đợt bán chưa mở: người đặt lời nhắc không bị gọi dậy lúc mở bán, và không thêm được đợt nào nữa. */
    @Test
    void nothingAboutACancelledShowIsAnnouncedOrSold() {
        Instant opens = Instant.now().plusSeconds(7_200);
        var phase = admin("/api/admin/performances/" + perf + "/sale-phases", Map.of("startsAt", opens.toString(),
                "endsAt", opens.plusSeconds(600).toString(), "perUserLimit", 2));
        var reminder = call(HttpMethod.PUT, "/api/sale-phases/" + phase.get("id") + "/reminder", ALICE, "unused", null);
        assertThat(reminder.getStatusCode().is2xxSuccessful()).as("%s", reminder.getBody()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM notification WHERE user_id = ?").param(ALICE).query(Integer.class).single()).isPositive();
        ok(cancelShow());
        assertThat(jdbc.sql("SELECT count(*) FROM notification WHERE user_id = ?").param(ALICE).query(Integer.class).single()).isZero();
        assertProblem(post("/api/admin/performances/" + perf + "/sale-phases", ADMIN, Map.of("startsAt", Instant.now().toString(),
                "endsAt", opens.toString(), "perUserLimit", 2)), 409, "sale-closed");
    }

    // ---------- phép kiểm tra ----------

    private long changeMismatches() {
        Object report = ReflectionTestUtils.invokeMethod(context.getBean("invariantController"), "check", perf);
        return (long) ReflectionTestUtils.invokeMethod(report, "changeMismatches");
    }

    private void notices(String... damages) {
        for (String damage : damages) {
            tx.executeWithoutResult(s -> {
                assertThat(jdbc.sql(damage).update()).as(damage).isPositive();
                assertThat(changeMismatches()).as(damage).isPositive();
                s.setRollbackOnly();
            });
        }
    }

    /** Phép kiểm tra phải bắt được lỗi, không chỉ luôn trả về 0. */
    @Test
    void theInvariantCheckNoticesEveryKindOfDamage() {
        returnsOpen(10);
        UUID order = bought(hold(ALICE, 2), ALICE, null);
        UUID gone = ticketsOf(order, ALICE).get(0);
        UUID trade = reserved(listed(ticketsOf(order, ALICE).get(1), ALICE, PRICE), BOB);
        purchase(trade, BOB);
        ok(giveBack(gone, ALICE));
        await("sent", () -> kept(order) == PRICE + PRICE / 10);
        awaitInvariants();
        notices("UPDATE refund SET amount = 1 WHERE id = '" + gone + "'",
                "UPDATE payment SET refunded = 0 WHERE order_id = '" + order + "'",
                "UPDATE payment SET refund_requested = refund_requested + 1 WHERE order_id = '" + order + "'",
                "UPDATE payment SET status = 'REFUNDED' WHERE order_id = '" + order + "'",
                "UPDATE ticket SET status = 'ISSUED' WHERE id = '" + gone + "'",
                "UPDATE ticket_return SET amount = 1 WHERE ticket_id = '" + gone + "'",
                "UPDATE ticket_return SET user_id = 5 WHERE ticket_id = '" + gone + "'",
                "UPDATE ticket_return SET restocked_at = NULL WHERE ticket_id = '" + gone + "'",
                "UPDATE order_item SET returned = 0 WHERE order_id = '" + order + "'",
                "UPDATE orders SET refunded_amount = 0 WHERE id = '" + order + "'");
        ok(cancelShow());
        awaitChangesDone();
        await("sent", () -> kept(order) == 0 && kept(trade) == 0);
        awaitInvariants();
        notices("UPDATE orders SET status = 'TICKET_ISSUED' WHERE id = '" + order + "'",
                "UPDATE ticket SET status = 'ISSUED' WHERE user_id = " + BOB + " AND performance_id = " + perf,
                "UPDATE resale_listing SET status = 'ACTIVE' WHERE performance_id = " + perf,
                "UPDATE resale_order SET status = 'PAID' WHERE id = '" + trade + "'",
                "UPDATE payment SET status = 'SUCCEEDED', refunded = 0, refund_requested = 0 WHERE order_id = '" + trade + "'");
    }
}
