package com.ticketing.pricing.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class PricingRuleTests {

    private static final Instant T0 = Instant.parse("2026-12-23T03:00:00Z");
    private static final Instant NOW = T0.plusSeconds(60);
    private static final long PRICE = 1_000_000;

    /** Kho 1.000 vé, đã bán 100 lúc T0. Bán tới 160 lúc NOW là vừa đúng nhịp: còn 840 vé trong 840 giây. */
    private static final PricingRule RULE = new PricingRule(1, 1, 1_000, 500_000, 1_500_000, 20, 60, NOW.plusSeconds(840), T0, 100);

    private static long next(long price, long sold) {
        return RULE.decide(price, sold, NOW).price();
    }

    @Test
    void onPaceKeepsThePrice() {
        assertThat(RULE.decide(PRICE, 160, NOW)).isEqualTo(new PricingRule.Decision(PRICE, 1.0));
        assertThat(next(1_234_567, 164)).as("lệch dưới 10% thì đứng yên, kể cả giá lẻ").isEqualTo(1_234_567);
        assertThat(next(1_234_567, 156)).isEqualTo(1_234_567);
    }

    @Test
    void stepGrowsWithTheErrorUpToTheLimit() {
        assertThat(next(PRICE, 189)).as("nhanh 1,54 lần").isEqualTo(1_107_000);
        assertThat(next(PRICE, 130)).as("chậm còn 0,48 lần").isEqualTo(897_000);
        assertThat(next(PRICE, 400)).as("nhanh 7 lần cũng chỉ tăng một bước").isEqualTo(1_200_000);
        assertThat(next(PRICE, 100)).as("không bán được vé nào").isEqualTo(800_000);
    }

    @Test
    void cancelledOrdersCountAsNoSales() {
        assertThat(RULE.decide(PRICE, 40, NOW)).isEqualTo(new PricingRule.Decision(800_000, 0));
    }

    @Test
    void staysInRange() {
        assertThat(next(1_400_000, 400)).isEqualTo(1_500_000);
        assertThat(next(550_000, 100)).isEqualTo(500_000);
    }

    /** Bán nhanh lúc đầu rồi đúng nhịp: chỉ nhìn tốc độ hiện tại, không đòi "trả lại" phần đã bán sớm. */
    @Test
    void looksAtTheCurrentPaceNotAtTheAccumulatedLead() {
        var ahead = new PricingRule(1, 1, 1_000, 500_000, 1_500_000, 20, 60, NOW.plusSeconds(840), T0, 800);
        assertThat(ahead.decide(PRICE, 813, NOW).price()).isEqualTo(PRICE);
    }

    @Test
    void decidesOnlyWhileThereIsSomethingLeftToSellAndTimeToSellIt() {
        assertThat(RULE.canDecide(999, NOW)).isTrue();
        assertThat(RULE.canDecide(1_000, NOW)).isFalse();
        assertThat(RULE.canDecide(160, RULE.sellOutBy())).isFalse();
        assertThat(RULE.canDecide(160, T0)).isFalse();
    }
}
