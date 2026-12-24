package com.ticketing.identity.internal;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import com.ticketing.identity.UserDirectory;
import com.ticketing.region.Peers;
import com.ticketing.shared.Ids;

@Component
class AccountDirectory implements UserDirectory {

    private static final Logger log = LoggerFactory.getLogger(AccountDirectory.class);

    private final JdbcClient jdbc;
    private final IdentityProperties props;
    private final Peers peers;

    AccountDirectory(JdbcClient jdbc, IdentityProperties props, Peers peers) {
        this.jdbc = jdbc;
        this.props = props;
        this.peers = peers;
    }

    /** Ở chế độ dev, user chỉ là một con số trong header; cho họ địa chỉ ở tên miền không bao giờ tồn tại (RFC 2606). */
    @Override
    public Contacts emails(Collection<Long> userIds) {
        Map<Long, String> found = new HashMap<>();
        Set<Long> askLater = new HashSet<>();
        if (props.trustUserHeader()) {
            userIds.forEach(id -> found.put(id, "user-" + id + "@dev.invalid"));
        }
        userIds.stream().collect(Collectors.groupingBy(id -> peers.knows(Ids.cellOf(id)) ? Ids.cellOf(id) : 0)).forEach((cell, ids) -> {
            try {
                found.putAll(cell == 0 ? registeredHere(ids) : registeredAt(cell, ids));
            } catch (RestClientException e) {
                log.warn("Cannot ask cell {} for {} accounts: {}", cell, ids.size(), e.toString());
                askLater.addAll(ids);
            }
        });
        return new Contacts(found, askLater);
    }

    private Map<Long, String> registeredAt(int cell, List<Long> ids) {
        return peers.of(cell).post().uri(PeerAccounts.PATH).body(ids).retrieve().body(new ParameterizedTypeReference<>() { });
    }

    Map<Long, String> registeredHere(Collection<Long> ids) {
        return jdbc.sql("SELECT id, email FROM user_account WHERE id = ANY(?)").param(new SqlArrayValue("bigint", ids.toArray()))
                .query((rs, i) -> Map.entry(rs.getLong(1), rs.getString(2))).list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
