package com.ticketing.identity;

import java.util.Optional;

/** Sự kiện thuộc ban tổ chức nào. Do module biết câu trả lời cài đặt: catalog, dashboard, hoặc bản HTTP hỏi core. */
public interface OrganizerLookup {

    enum Kind {
        EVENT, PERFORMANCE, PRICE_ZONE,
        /** Chính ban tổ chức đó. */
        ORGANIZER
    }

    /** @return rỗng nếu không có thứ này, hoặc sự kiện chưa giao cho ban tổ chức nào */
    Optional<Long> organizerOf(Kind kind, long id);
}
