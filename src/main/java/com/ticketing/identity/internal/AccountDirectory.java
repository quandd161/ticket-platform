package com.ticketing.identity.internal;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

import com.ticketing.identity.UserDirectory;

@Component
class AccountDirectory implements UserDirectory {

    private final JdbcClient jdbc;
    private final IdentityProperties props;

    AccountDirectory(JdbcClient jdbc, IdentityProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    /** Ở chế độ dev, user chỉ là một con số trong header; cho họ địa chỉ ở tên miền không bao giờ tồn tại (RFC 2606). */
    @Override
    public Map<Long, String> emails(Collection<Long> userIds) {
        Map<Long, String> found = new HashMap<>();
        if (props.trustUserHeader()) {
            userIds.forEach(id -> found.put(id, "user-" + id + "@dev.invalid"));
        }
        jdbc.sql("SELECT id, email FROM user_account WHERE id = ANY(?)").param(new SqlArrayValue("bigint", userIds.toArray()))
                .query(rs -> {
                    found.put(rs.getLong(1), rs.getString(2));
                });
        return found;
    }
}
