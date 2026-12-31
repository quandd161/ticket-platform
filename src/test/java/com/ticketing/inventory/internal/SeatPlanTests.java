package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;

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
        return plan.adjacent(ZONE, quantity, id -> !taken.contains(id), 100, false);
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

    /** Mọi độ dài đoạn trống và số ghế nhỏ: nhóm được đề nghị không để lẻ ghế trừ khi không tránh được, và bán lần lượt thì vẫn bán được nhiều như cũ. */
    @Test
    void offeredGroupsLeaveNoOrphansAndLoseNoSales() {
        for (int length = 1; length <= 14; length++) {
            SeatPlan plan = plan(1, IntStream.rangeClosed(1, length).toArray());
            for (int quantity = 1; quantity <= 5; quantity++) {
                for (int seed = 0; seed < 20; seed++) {
                    var random = new Random(seed);
                    Set<Long> taken = new HashSet<>();
                    int sold = 0;
                    while (true) {
                        var groups = plan.adjacent(ZONE, quantity, id -> !taken.contains(id), 100, true);
                        assertThat(groups.stream().flatMap(List::stream)).doesNotHaveDuplicates().noneMatch(taken::contains);
                        for (var g : groups) {
                            assertThat(plan.orphans(g, id -> !taken.contains(id))).as("%d ghế, lấy %d, đã bán %s, đề nghị %s", length, quantity, taken, g).isEmpty();
                        }
                        assertThat(groups.isEmpty()).isEqualTo(find(plan, quantity, taken).isEmpty());
                        if (groups.isEmpty()) {
                            break;
                        }
                        taken.addAll(groups.get(random.nextInt(groups.size())));
                        sold++;
                    }
                    assertThat(sold).as("%d ghế, lấy %d", length, quantity).isEqualTo(length / quantity);
                }
            }
        }
    }

    @Test
    void findsTheSeatsAChoiceWouldLeaveAlone() {
        SeatPlan plan = plan(2, 1, 2, 3, 4, 5, 6, 8, 9);
        assertThat(plan.orphans(List.of(102L), id -> true)).containsExactly(101L);
        assertThat(plan.orphans(List.of(101L, 103L), id -> true)).containsExactly(102L);
        assertThat(plan.orphans(List.of(102L, 205L), id -> true)).as("hai hàng").containsExactlyInAnyOrder(101L, 206L);
        assertThat(plan.orphans(List.of(103L, 104L), id -> true)).isEmpty();
        assertThat(plan.orphans(List.of(108L), id -> true)).as("đoạn 2 ghế sau lối đi: mua một thì phải lẻ một").isEmpty();
        assertThat(plan.orphans(List.of(102L), id -> id != 104)).as("3 ghế trống, lấy giữa").containsExactlyInAnyOrder(101L, 103L);
        assertThat(plan.orphans(List.of(103L), id -> id != 102 && id != 104)).as("chính ghế lẻ").isEmpty();
        assertThat(plan.orphans(List.of(999L), id -> true)).isEmpty();
    }

    @Test
    void unknownZoneHasNothing() {
        assertThat(plan(1, 1, 2).adjacent(99, 1, id -> true, 10, true)).isEmpty();
    }
}
