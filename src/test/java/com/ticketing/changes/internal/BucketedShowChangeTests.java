package com.ticketing.changes.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** v2c: vé trả lại về đúng một bucket. */
@TestPropertySource(properties = "ticketing.inventory.ga-strategy=V2C_BUCKETED")
class BucketedShowChangeTests extends ShowChangeFlowTests {

    /** Dòng tổng của kho chia bucket luôn là 0: vé rơi vào đó thì vẫn đếm đủ mà không ai mua được. */
    @Test
    void aReturnedTicketIsInABucket() {
        returnsOpen(0);
        giveBack(tickets(ALICE, 2).getFirst(), ALICE);
        awaitConsistent(CAPACITY - 1);
        assertThat(jdbc.sql("SELECT available FROM ga_inventory WHERE id = ?").param(ga).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT sum(available) FROM ga_inventory_bucket WHERE ga_inventory_id = ?").param(ga).query(Integer.class).single())
                .isEqualTo(CAPACITY - 1);
    }
}
