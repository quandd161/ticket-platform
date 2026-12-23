package com.ticketing.pricing.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;
import com.ticketing.catalog.CatalogApi;
import com.ticketing.shared.BusinessException;

/** Giá đổi trong lúc bán (ADR-0023), qua HTTP. */
@TestPropertySource(properties = "ticketing.pricing.tick=50ms")
@SuppressWarnings({ "rawtypes", "unchecked" })
class PricingFlowTests extends SaleFlowTest {

    @Autowired
    PricingService pricing;
    @Autowired
    CatalogApi catalog;
    @Autowired
    TransactionTemplate tx;

    private long zone;

    @BeforeEach
    void zone() {
        zone = jdbc.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = 'GA'").param(perf).query(Long.class).single();
    }

    // ---------- tiện ích ----------

    private ResponseEntity<Map> put(String path, Map<String, ?> body) {
        return call(HttpMethod.PUT, "/api/admin/price-zones/" + zone + path, USER, "unused", body);
    }

    private Instant setPrice(long price) {
        var res = put("/price", Map.of("price", price));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
        return Instant.parse((String) res.getBody().get("effectiveAt"));
    }

    /** Một lần đổi giá trong quá khứ, thay cho việc chờ. */
    private void changed(Duration ago, long price) {
        jdbc.sql("INSERT INTO price_change (price_zone_id, effective_at, price, reason) VALUES (?, ?, ?, 'test')")
                .params(zone, Timestamp.from(Instant.now().minus(ago)), price).update();
    }

    private long total(UUID orderId, long user) {
        return ((Number) call(HttpMethod.GET, "/api/orders/" + orderId, user, "unused", null).getBody().get("totalAmount")).longValue();
    }

    private long pays(long user) {
        return total(order(hold(user, 1), user), user);
    }

    private Map prices() {
        return http.get().uri("/api/performances/{p}/prices", perf).retrieve().body(Map.class);
    }

    private static Map standing(Map view) {
        return ((List<Map>) view.get("priceZones")).stream().filter(z -> "GA".equals(z.get("code"))).findFirst().orElseThrow();
    }

    private Map overview() {
        return http.get().uri("/api/admin/performances/{p}/pricing", perf).retrieve().body(Map.class);
    }

    private List<Map> changes() {
        return (List<Map>) overview().get("changes");
    }

    private Map<String, Object> rule(Map<String, Object> overrides) {
        var spec = new HashMap<String, Object>(Map.of("minPrice", 500_000, "maxPrice", 3_000_000, "maxStepPercent", 10, "intervalSeconds", 40,
                "sellOutBy", Instant.now().plusSeconds(1_800).toString()));
        spec.putAll(overrides);
        return spec;
    }

    private void saveRule(Map<String, Object> overrides) {
        var res = put("/pricing-rule", rule(overrides));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
    }

    /** Coi như lần chạy trước là {@code ago}, rồi chờ job chạy. */
    private void nextRun(Duration ago) {
        var last = Timestamp.from(Instant.now().minus(ago));
        jdbc.sql("UPDATE pricing_rule SET last_run_at = ? WHERE price_zone_id = ?").params(last, zone).update();
        await("the job ran", () -> jdbc.sql("SELECT last_run_at > ? FROM pricing_rule WHERE price_zone_id = ?").params(last, zone).query(Boolean.class).single());
    }

    // ---------- người mua trả giá nào ----------

    @Test
    void priceIsFixedWhenTheTicketsAreHeldNotAtCheckout() {
        UUID held = hold(1, 2);
        Instant effective = setPrice(1_000_000);
        await("effective", () -> Instant.now().isAfter(effective));
        assertThat(total(order(held, 1), 1)).isEqualTo(2 * PRICE);
        assertThat(pays(2)).isEqualTo(1_000_000);
        awaitConsistent(CAPACITY - 3);
    }

    @Test
    void aRecentIncreaseDoesNotApplyYet() {
        changed(Duration.ofSeconds(30), 2_000_000);
        assertThat(pays(1)).isEqualTo(PRICE);
        awaitConsistent(CAPACITY - 1);
    }

    @Test
    void buyerPaysTheLowestPriceOfTheLastMinute() {
        changed(Duration.ofSeconds(30), 2_000_000);
        changed(Duration.ofSeconds(20), 1_200_000);
        changed(Duration.ofSeconds(10), 1_800_000);
        assertThat(pays(1)).isEqualTo(1_200_000);
        awaitConsistent(CAPACITY - 1);
    }

    @Test
    void protectionEndsAfterAMinute() {
        changed(Duration.ofSeconds(200), 1_000_000);
        changed(Duration.ofSeconds(62), 2_000_000);
        assertThat(pays(1)).isEqualTo(2_000_000);
        changed(Duration.ofSeconds(5), 2_500_000);
        assertThat(pays(2)).as("giá có hiệu lực từ trước khoảng 60 giây vẫn được tính").isEqualTo(2_000_000);
        awaitConsistent(CAPACITY - 2);
    }

    @Test
    void otherZonesKeepTheirPrice() {
        changed(Duration.ofSeconds(90), 9_000_000);
        long vip = jdbc.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = 'VIP'").param(perf).query(Long.class).single();
        assertThat(catalog.prices(List.of(vip, zone), Instant.now())).extractingByKey(vip).extracting(p -> p.amount()).isEqualTo(VIP_PRICE);
    }

    // ---------- giá đang hiện ----------

    /** Bản cache không bao giờ được chậm hơn giờ hiệu lực. */
    @Test
    void newPriceShowsExactlyWhenItTakesEffect() {
        assertThat(standing(prices())).containsEntry("price", (int) PRICE);
        Instant before = Instant.now();
        Instant effective = setPrice(1_800_000);
        assertThat(effective).isAfter(before.plusSeconds(1));
        for (Instant end = effective.plusMillis(1_200); Instant.now().isBefore(end); sleep(5)) {
            Map shown = prices();
            boolean live = !Instant.parse((String) shown.get("serverTime")).isBefore(effective);
            assertThat(standing(shown)).as("%s", shown).containsEntry("price", live ? 1_800_000 : (int) PRICE).containsEntry("basePrice", (int) PRICE);
        }
        assertThat(standing(http.get().uri("/api/performances/{p}", perf).retrieve().body(Map.class))).containsEntry("price", 1_800_000);
        assertThat(changes()).singleElement().satisfies(c -> assertThat(c).containsEntry("price", 1_800_000).containsEntry("reason", "manual"));
    }

    @Test
    void pricesAreNotInTheLongCachedSeatMap() {
        var res = http.get().uri("/api/performances/{p}/seat-map", perf).retrieve().toEntity(Map.class);
        assertThat(((List<Map>) res.getBody().get("priceZones")).getFirst()).containsOnlyKeys("id", "code", "name");
        var shown = http.get().uri("/api/performances/{p}/prices", perf).retrieve().toEntity(Map.class);
        assertThat(shown.getHeaders().getCacheControl()).isEqualTo("max-age=1, public");
        assertProblem(http.get().uri("/api/performances/999999999/prices").retrieve().toEntity(Map.class), 404, "not-found");
    }

    // ---------- đổi giá ----------

    @Test
    void concurrentChangesAreAllKeptInOrder() throws Exception {
        concurrently(i -> setPrice(1_000_000 + i), 20);
        assertThat(jdbc.sql("SELECT count(DISTINCT effective_at) FROM price_change WHERE price_zone_id = ?").param(zone).query(Integer.class).single()).isEqualTo(20);
        long last = catalog.latestPrice(zone);
        var same = put("/price", Map.of("price", last));
        assertThat(same.getBody()).containsEntry("effectiveAt", null);
        assertThat(changes()).hasSize(20);
    }

    /** Server khác có đồng hồ nhanh hơn vừa đổi giá: lần đổi sau vẫn phải đứng sau, nếu không giá cũ sẽ đè lên giá mới. */
    @Test
    void theLatestDecisionWinsEvenWhenClocksDiffer() {
        changed(Duration.ofSeconds(-5), 1_900_000);
        Instant ahead = jdbc.sql("SELECT effective_at FROM price_change WHERE price_zone_id = ?").param(zone).query(Timestamp.class).single().toInstant();
        assertThat(setPrice(1_700_000)).isAfter(ahead);
        assertThat(catalog.latestPrice(zone)).isEqualTo(1_700_000);
    }

    /** Commit muộn hơn giờ hiệu lực thì có người đã mua theo giá cũ ở "quá khứ" mới. */
    @Test
    void aSlowChangeIsRolledBack() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            catalog.changePrice(zone, 1, "slow");
            sleep(1_100);
        })).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.type()).isEqualTo("price-change-too-slow"));
        assertThat(changes()).isEmpty();
        assertThatThrownBy(() -> catalog.changePrice(zone, 1, "no transaction")).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void rejectsBadPrices() {
        assertProblem(put("/price", Map.of()), 400, "invalid-request");
        assertProblem(put("/price", Map.of("price", -1)), 400, "invalid-request");
        saveRule(Map.of());
        assertProblem(put("/price", Map.of("price", 499_999)), 409, "price-out-of-range");
        assertProblem(put("/price", Map.of("price", 3_000_001)), 409, "price-out-of-range");
        zone = 999_999_999;
        assertProblem(put("/price", Map.of("price", 1)), 404, "not-found");
        assertProblem(put("/pricing-rule", rule(Map.of())), 404, "not-found");
    }

    @Test
    void rejectsBadRules() {
        for (Map<String, Object> bad : List.<Map<String, Object>>of(Map.of("minPrice", 0), Map.of("maxPrice", 499_999), Map.of("maxStepPercent", 0),
                Map.of("maxStepPercent", 51), Map.of("intervalSeconds", 0), Map.of("sellOutBy", Instant.now().minusSeconds(1).toString()))) {
            assertProblem(put("/pricing-rule", rule(bad)), 400, "invalid-request");
        }
        assertProblem(put("/pricing-rule", Map.of("minPrice", 1)), 400, "invalid-request");
        assertProblem(put("/pricing-rule", rule(Map.of("minPrice", PRICE + 1))), 409, "price-out-of-range");
        assertProblem(put("/pricing-rule", rule(Map.of("maxPrice", PRICE - 1))), 409, "price-out-of-range");
        assertThat((List) overview().get("rules")).isEmpty();
    }

    // ---------- luật tự đổi giá ----------

    @Test
    void priceRisesWhenTicketsSellTooFast() {
        saveRule(Map.of());
        for (int user = 1; user <= 5; user++) {
            order(hold(user, 4), user); // chưa trả tiền cũng tính là nhu cầu
        }
        nextRun(Duration.ofSeconds(45));
        assertThat(changes()).singleElement().satisfies(c -> assertThat(c).containsEntry("price", 1_650_000).extractingByKey("reason").asString().contains("sold 20 of 100"));
        assertThat(((List<Map>) overview().get("rules")).getFirst()).containsEntry("lastSold", 20).containsEntry("capacity", CAPACITY);
        // Chu kỳ sau không bán thêm được vé nào: hạ từ giá vừa quyết định, không phải từ giá gốc
        nextRun(Duration.ofSeconds(45));
        assertThat(changes()).hasSize(2).first().satisfies(c -> assertThat(c).containsEntry("price", 1_485_000));
        awaitConsistent(CAPACITY - 20);
    }

    @Test
    void cancelledOrdersAreNotDemand() {
        saveRule(Map.of());
        for (int user = 1; user <= 5; user++) {
            UUID id = order(hold(user, 4), user);
            assertThat(cancel(id, user).getStatusCode().is2xxSuccessful()).isTrue();
        }
        nextRun(Duration.ofSeconds(45));
        assertThat(changes()).singleElement().satisfies(c -> assertThat(c).containsEntry("price", 1_350_000));
    }

    @Test
    void waitsForAWholeIntervalOnSale() {
        saveRule(Map.of());
        nextRun(Duration.ofSeconds(120)); // đợt bán mới mở được 60 giây
        assertThat(changes()).isEmpty();
        nextRun(Duration.ofSeconds(45));
        assertThat(changes()).hasSize(1);
    }

    @Test
    void manyInstancesDecideOncePerInterval() throws Exception {
        saveRule(Map.of());
        for (int round = 1; round <= 5; round++) {
            jdbc.sql("UPDATE pricing_rule SET last_run_at = ? WHERE price_zone_id = ?").params(Timestamp.from(Instant.now().minusSeconds(45)), zone).update();
            concurrently(i -> { pricing.tick(); return null; }, 8);
            await("decided", () -> jdbc.sql("SELECT last_run_at > now() - interval '30 seconds' FROM pricing_rule WHERE price_zone_id = ?").param(zone).query(Boolean.class).single());
            assertThat(changes()).hasSize(round);
        }
    }

    @Test
    void editingARuleKeepsItsMeasurementAndRemovingItFreezesThePrice() {
        saveRule(Map.of());
        order(hold(1, 4), 1);
        Object measuredFrom = ((List<Map>) overview().get("rules")).getFirst().get("lastRunAt");
        saveRule(Map.of("maxPrice", 1_600_000, "maxStepPercent", 20));
        assertThat(((List<Map>) overview().get("rules"))).singleElement().satisfies(r -> assertThat(r).containsEntry("lastRunAt", measuredFrom)
                .containsEntry("lastSold", 0).containsEntry("maxPrice", 1_600_000).containsEntry("maxStepPercent", 20));
        nextRun(Duration.ofSeconds(45));
        assertThat(changes()).singleElement().satisfies(c -> assertThat(c).containsEntry("price", 1_600_000));
        http.delete().uri("/api/admin/price-zones/{z}/pricing-rule", zone).retrieve().toBodilessEntity();
        assertThat((List) overview().get("rules")).isEmpty();
        assertThat(catalog.latestPrice(zone)).isEqualTo(1_600_000);
    }

    @Test
    void seatedZonesCountTheirSeats() {
        zone = jdbc.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = 'VIP'").param(perf).query(Long.class).single();
        saveRule(Map.of("maxPrice", 9_000_000));
        assertThat(((List<Map>) overview().get("rules")).getFirst()).containsEntry("capacity", ROWS * SEATS_PER_ROW);
    }

    // ---------- kiểm tra chéo ----------

    @Test
    void auditFindsAWrongPrice() {
        changed(Duration.ofSeconds(30), 1_200_000);
        UUID id = order(hold(1, 1), 1);
        awaitConsistent(CAPACITY - 1);
        jdbc.sql("UPDATE order_item SET unit_price = ? WHERE order_id = ?").params(PRICE, id).update();
        assertThat(http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class)).containsEntry("priceMismatches", 1).containsEntry("ok", false);
    }

    /** Hai thay đổi giá trùng giờ thì không biết giá nào đúng, nên DB cũng không cho. */
    @Test
    void databaseRejectsTwoPricesAtTheSameInstant() {
        Instant at = Instant.now().plusSeconds(60);
        String insert = "INSERT INTO price_change (price_zone_id, effective_at, price, reason) VALUES (?, ?, 1, 'test')";
        jdbc.sql(insert).params(zone, Timestamp.from(at)).update();
        assertThatThrownBy(() -> jdbc.sql(insert).params(zone, Timestamp.from(at)).update()).isInstanceOf(DataAccessException.class);
    }
}
