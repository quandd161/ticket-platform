package com.ticketing.campaign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class OpenPhasesTests {

    private boolean down;
    private int reads;

    private final OpenPhases.Source source = new OpenPhases.Source() {
        @Override
        public List<SalePhase> phases(long performanceId) {
            reads++;
            if (down) {
                throw new IllegalStateException("core is down");
            }
            return List.of(new SalePhase(1, SalePhase.Kind.GENERAL, Instant.EPOCH, Instant.MAX, 4));
        }

        @Override
        public boolean hasAccess(long salePhaseId, long userId) {
            return false;
        }
    };

    /** Service core chết: suất diễn đã biết lịch thì vẫn bán tiếp, suất chưa biết thì báo lỗi. */
    @Test
    void keepsSellingFromTheLastKnownScheduleWhenTheSourceIsDown() throws Exception {
        var open = new OpenPhases(source);
        assertThat(open.find(1, 7, Instant.now()).id()).isEqualTo(1);
        down = true;
        Thread.sleep(5_100); // hết hạn cache
        assertThat(open.find(1, 7, Instant.now()).id()).isEqualTo(1);
        assertThat(open.find(1, 7, Instant.now()).id()).isEqualTo(1);
        assertThat(reads).isEqualTo(2); // không hỏi lại ở mỗi request trong lúc nguồn chết
        assertThatThrownBy(() -> open.find(2, 7, Instant.now())).isInstanceOf(IllegalStateException.class);
    }
}
