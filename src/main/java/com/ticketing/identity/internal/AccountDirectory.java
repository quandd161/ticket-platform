package com.ticketing.identity.internal;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import com.ticketing.identity.UserDirectory;
import com.ticketing.region.Peers;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

@Component
class AccountDirectory implements UserDirectory {

    private static final Logger log = LoggerFactory.getLogger(AccountDirectory.class);

    private static final Pattern DEV_EMAIL = Pattern.compile("user-(\\d{1,18})@dev\\.invalid");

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

    /** Cụm này trước: một người có thể có tài khoản ở cả hai cụm, và vé đang nằm ở cụm này. */
    @Override
    public Optional<Long> findByEmail(String email) {
        String wanted = email.strip().toLowerCase(Locale.ROOT);
        var dev = DEV_EMAIL.matcher(wanted);
        if (props.trustUserHeader() && dev.matches()) {
            return Optional.of(Long.valueOf(dev.group(1)));
        }
        var here = registeredHere(wanted);
        if (here.isPresent()) {
            return here;
        }
        for (int cell : peers.cells()) {
            try {
                Long id = peers.of(cell).post().uri(PeerAccounts.BY_EMAIL).body(new PeerAccounts.EmailQuery(wanted)).retrieve().body(PeerAccounts.Found.class).userId();
                if (id != null) {
                    return Optional.of(id);
                }
            } catch (RestClientException e) {
                log.warn("Cannot ask cell {} for an account: {}", cell, e.toString());
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "accounts-unavailable", "Cannot look up this email right now, retry shortly");
            }
        }
        return Optional.empty();
    }

    /** Chỉ tài khoản đã xác minh: ai cũng gõ được email của người khác lúc đăng ký. */
    Optional<Long> registeredHere(String email) {
        return jdbc.sql("SELECT id FROM user_account WHERE email = ? AND email_verified_at IS NOT NULL").param(email).query(Long.class).optional();
    }

    /** Máy quét không có hộp thư (ADR-0033). */
    Map<Long, String> registeredHere(Collection<Long> ids) {
        return jdbc.sql("SELECT id, email FROM user_account WHERE id = ANY(?) AND scanner_name IS NULL").param(new SqlArrayValue("bigint", ids.toArray()))
                .query((rs, i) -> Map.entry(rs.getLong(1), rs.getString(2))).list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
