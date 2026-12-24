package com.ticketing.payment;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Sổ các khoản phải chuyển ra ngoài qua {@link PaymentApi#payOut}. Module giữ sổ cài đặt interface này để payment đối chiếu với sao kê của cổng (ADR-0025). */
public interface PayoutLedger {

    enum State {
        /** Chưa chuyển, hoặc đã gọi cổng mà chưa biết kết quả. Sẽ được gọi lại với cùng reference. */
        WAITING,
        /** Đang giữ lại, hoặc đã bỏ hẳn: không được chuyển. */
        WITHHELD, SENT
    }

    record Entry(State state, long amount, String currency) {
    }

    /** Reference không có trong sổ thì không có trong kết quả. */
    Map<UUID, Entry> find(Collection<UUID> references);

    /** Các khoản đã ghi là chuyển xong trong khoảng này. */
    Set<UUID> sentBetween(Instant from, Instant to);
}
