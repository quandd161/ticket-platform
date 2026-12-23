package com.ticketing.identity;

import java.util.Collection;
import java.util.Map;

/** API công khai của module identity. */
public interface UserDirectory {

    /** Email theo id tài khoản. Tài khoản không tồn tại thì không có trong kết quả. */
    Map<Long, String> emails(Collection<Long> userIds);
}
