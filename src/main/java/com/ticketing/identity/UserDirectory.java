package com.ticketing.identity;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** API công khai của module identity. */
public interface UserDirectory {

    /**
     * @param emails   email theo id. Tài khoản không tồn tại thì không có ở đây
     * @param askLater tài khoản thuộc cụm khác mà lúc này không hỏi được (ADR-0024)
     */
    record Contacts(Map<Long, String> emails, Set<Long> askLater) {
    }

    Contacts emails(Collection<Long> userIds);

    /** Chỉ tính tài khoản đã xác minh email. Không phân biệt hoa thường. Cụm khác không trả lời thì ném {@code 503}, không coi là "không có tài khoản". */
    Optional<Long> findByEmail(String email);
}
