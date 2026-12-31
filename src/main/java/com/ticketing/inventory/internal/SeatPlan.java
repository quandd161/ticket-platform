package com.ticketing.inventory.internal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongPredicate;
import java.util.stream.Collectors;

import com.ticketing.inventory.SeatPosition;

/** Các hàng ghế theo khu giá, hàng tốt trước, để tìm ghế liền nhau. */
record SeatPlan(Map<Long, List<Row>> rowsByZone, Map<Long, Row> rowOfSeat) {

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
        Map<Long, Row> rowOfSeat = HashMap.newHashMap(layout.size());
        byZone.values().forEach(rows -> rows.forEach(row -> row.seats().forEach(seat -> rowOfSeat.put(seat.seatId(), row))));
        return new SeatPlan(byZone, rowOfSeat);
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
     *
     * @param avoidOrphans bỏ những nhóm để lại một ghế lẻ; không bao giờ vì thế mà hết nhóm
     */
    List<List<Long>> adjacent(long priceZoneId, int quantity, LongPredicate free, int limit, boolean avoidOrphans) {
        List<List<Long>> found = new ArrayList<>();
        for (Row row : rowsByZone.getOrDefault(priceZoneId, List.of())) {
            List<List<SeatPosition>> groups = new ArrayList<>();
            for (var run : runs(row, free)) {
                int spare = run.size() - quantity;
                for (int from = 0; from <= spare; from += quantity) {
                    // Nhóm cuối đẩy sát mép phải khi nó để thừa đúng một ghế
                    boolean last = from + quantity > spare;
                    int at = avoidOrphans && last && spare - from == 1 ? from + 1 : from;
                    if (!avoidOrphans || spare == 1 || at != 1 && spare - at != 1) {
                        groups.add(run.subList(at, at + quantity));
                    }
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

    /**
     * Những ghế sẽ nằm lẻ một mình giữa các ghế đã bán nếu {@code chosen} được giữ. Đoạn trống chỉ dài hơn số ghế cần lấy đúng một ghế thì không ai tránh được, nên
     * không tính.
     */
    List<Long> orphans(Collection<Long> chosen, LongPredicate free) {
        Set<Long> taken = Set.copyOf(chosen);
        List<Long> orphans = new ArrayList<>();
        chosen.stream().map(rowOfSeat::get).filter(Objects::nonNull).distinct().forEach(row -> {
            for (var run : runs(row, free)) {
                long wanted = run.stream().filter(s -> taken.contains(s.seatId())).count();
                if (wanted > 0 && run.size() - wanted > 1) {
                    runs(new Row(run), id -> !taken.contains(id)).stream().filter(left -> left.size() == 1).forEach(left -> orphans.add(left.getFirst().seatId()));
                }
            }
        });
        return orphans;
    }

    /** Các đoạn ghế trống liền nhau. Lối đi (số ghế nhảy) cũng cắt đoạn. */
    private static List<List<SeatPosition>> runs(Row row, LongPredicate free) {
        List<List<SeatPosition>> runs = new ArrayList<>();
        List<SeatPosition> run = new ArrayList<>();
        for (SeatPosition seat : row.seats()) {
            boolean isFree = free.test(seat.seatId());
            if (!run.isEmpty() && (!isFree || run.getLast().number() + 1 != seat.number())) {
                runs.add(run);
                run = new ArrayList<>();
            }
            if (isFree) {
                run.add(seat);
            }
        }
        if (!run.isEmpty()) {
            runs.add(run);
        }
        return runs;
    }

    long countFree(long priceZoneId, LongPredicate free) {
        return rowsByZone.getOrDefault(priceZoneId, List.of()).stream().flatMap(r -> r.seats().stream())
                .filter(s -> free.test(s.seatId())).count();
    }
}
