package com.ticketing.inventory.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;
import java.util.stream.Collectors;

import com.ticketing.inventory.SeatPosition;

/** Các hàng ghế theo khu giá, hàng tốt trước, để tìm ghế liền nhau. */
record SeatPlan(Map<Long, List<Row>> rowsByZone) {

    /** @param seats tăng dần theo số ghế */
    record Row(List<SeatPosition> seats) {
        double centre() {
            return (seats.getFirst().number() + seats.getLast().number()) / 2.0;
        }
    }

    /** @param layout theo thứ tự hàng tốt trước, trong hàng thì theo số ghế */
    static SeatPlan of(List<SeatRepository.PlacedSeat> layout) {
        record RowKey(long section, int row) {
        }
        Map<Long, List<Row>> byZone = new LinkedHashMap<>();
        layout.stream().collect(Collectors.groupingBy(SeatRepository.PlacedSeat::priceZoneId)).forEach((zone, seats) ->
                byZone.put(zone, seats.stream()
                        .collect(Collectors.groupingBy(s -> new RowKey(s.sectionId(), s.position().rowNo()), LinkedHashMap::new,
                                Collectors.mapping(SeatRepository.PlacedSeat::position, Collectors.toList())))
                        .values().stream().map(Row::new).toList()));
        return new SeatPlan(byZone);
    }

    boolean isEmpty() {
        return rowsByZone.isEmpty();
    }

    boolean hasZone(long priceZoneId) {
        return rowsByZone.containsKey(priceZoneId);
    }

    /**
     * Tối đa {@code limit} nhóm {@code quantity} ghế trống liền nhau, tốt trước: hàng trên trước, trong hàng thì gần giữa trước.
     * Các nhóm không chồng nhau, nên hai người chọn hai nhóm khác nhau thì không tranh nhau.
     */
    List<List<Long>> adjacent(long priceZoneId, int quantity, LongPredicate free, int limit) {
        List<List<Long>> found = new ArrayList<>();
        for (Row row : rowsByZone.getOrDefault(priceZoneId, List.of())) {
            List<List<SeatPosition>> groups = new ArrayList<>();
            List<SeatPosition> group = new ArrayList<>();
            for (SeatPosition seat : row.seats()) {
                if (!free.test(seat.seatId())) {
                    group.clear();
                    continue;
                }
                if (!group.isEmpty() && group.getLast().number() + 1 != seat.number()) {
                    group.clear(); // lối đi
                }
                group.add(seat);
                if (group.size() == quantity) {
                    groups.add(List.copyOf(group));
                    group.clear();
                }
            }
            groups.sort(Comparator.comparingDouble(
                    g -> Math.abs((g.getFirst().number() + g.getLast().number()) / 2.0 - row.centre())));
            for (var g : groups) {
                found.add(g.stream().map(SeatPosition::seatId).toList());
                if (found.size() == limit) {
                    return found;
                }
            }
        }
        return found;
    }

    long countFree(long priceZoneId, LongPredicate free) {
        return rowsByZone.getOrDefault(priceZoneId, List.of()).stream().flatMap(r -> r.seats().stream())
                .filter(s -> free.test(s.seatId())).count();
    }
}
