package com.ticketing.dashboard.internal;

import java.util.Map;
import java.util.TreeMap;

/** Số liệu của một suất diễn, giữ trong Kafka Streams. */
record Totals(Sales sales, Tickets tickets) {

    Totals {
        sales = sales == null ? Sales.NONE : sales;
        tickets = tickets == null ? Tickets.NONE : tickets;
    }

    /** @param revenue tiền thực thu, đã trừ {@code discount} và tiền các vé trả lại */
    record Sales(long orders, long revenue, long discount) {

        static final Sales NONE = new Sales(0, 0, 0);

        Sales add(Rows.Order o) {
            return new Sales(orders + 1, revenue + o.revenue(), discount + o.discountAmount());
        }

        Sales subtract(Rows.Order o) {
            return new Sales(orders - 1, revenue - o.revenue(), discount - o.discountAmount());
        }
    }

    /** @param zones theo id khu giá. Suất diễn chỉ có vài khu nên gộp chung một dòng */
    record Tickets(Map<Long, Zone> zones) {

        static final Tickets NONE = new Tickets(Map.of());

        /** @param issued mọi vé đã phát, gồm cả vé đã dùng và bị thu hồi; vé bán lại chỉ tính một lần */
        record Zone(long issued, long checkedIn, long revoked) {
        }

        Tickets count(Rows.Ticket t, int n) {
            var all = new TreeMap<>(zones);
            Zone z = all.getOrDefault(t.priceZoneId(), new Zone(0, 0, 0));
            all.put(t.priceZoneId(), new Zone(z.issued() + n, z.checkedIn() + (t.status().equals("CHECKED_IN") ? n : 0),
                    z.revoked() + (t.status().equals("VOID") ? n : 0)));
            return new Tickets(all);
        }
    }
}
