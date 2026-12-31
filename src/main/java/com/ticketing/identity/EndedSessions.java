package com.ticketing.identity;

import java.time.Instant;
import java.util.Map;

/** Nơi biết tài khoản nào vừa bị kết thúc phiên: DB, hoặc service core khi chạy tách. */
public interface EndedSessions {

    /** @return id tài khoản → thế hệ token thấp nhất còn dùng được, của các tài khoản bị kết thúc phiên từ {@code since} */
    Map<Long, Integer> endedSince(Instant since);
}
