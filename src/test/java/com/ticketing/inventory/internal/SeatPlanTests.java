package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.ticketing.inventory.SeatPosition;

class SeatPlanTests {

    private static final long ZONE = 1;

    /** Id ghế = hàng * 100 + số ghế. */
    private static SeatPlan plan(int rows, int... numbers) {
        List<SeatRepository.PlacedSeat> seats = new ArrayList<>();
        for (int r = 1; r <= rows; r++) {
            for (int n : numbers) {
                seats.add(new SeatRepository.PlacedSeat(ZONE, 7, new SeatPosition(r * 100L + n, r, n)));
            }
        }
        return SeatPlan.of(seats);
    }

    private static List<List<Long>> find(SeatPlan plan, int quantity, Set<Long> taken) {
        return plan.adjacent(ZONE, quantity, id -> !taken.contains(id), 100);
    }

    @Test
    void prefersFrontRowsThenTheMiddle() {
        var groups = find(plan(2, 1, 2, 3, 4, 5, 6), 2, Set.of());
        assertThat(groups).hasSize(6).startsWith(List.of(103L, 104L));
        assertThat(groups.subList(3, 6)).allSatisfy(g -> assertThat(g.getFirst()).isGreaterThan(200));
        assertThat(groups.stream().flatMap(List::stream)).doesNotHaveDuplicates();
    }

    @Test
    void neverCrossesATakenSeatAnAisleOrARow() {
        assertThat(find(plan(1, 1, 2, 3, 4, 5), 3, Set.of(103L))).isEmpty();
        assertThat(find(plan(1, 1, 2, 4, 5), 3, Set.of())).isEmpty(); // lối đi ở giữa 2 và 4
        assertThat(find(plan(1, 1, 2, 4, 5), 2, Set.of())).containsExactlyInAnyOrder(List.of(101L, 102L), List.of(104L, 105L));
        assertThat(find(plan(3, 1, 2), 3, Set.of())).isEmpty();
    }

    @Test
    void findsTheOnlyRunWhereverItStarts() {
        assertThat(find(plan(1, 1, 2, 3, 4, 5, 6), 3, Set.of(101L, 105L))).containsExactly(List.of(102L, 103L, 104L));
    }

    @Test
    void unknownZoneHasNothing() {
        assertThat(plan(1, 1, 2).adjacent(99, 1, id -> true, 10)).isEmpty();
    }
}
