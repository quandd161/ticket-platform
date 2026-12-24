package com.ticketing.region.internal;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.ticketing.region.RegionProperties;
import com.ticketing.shared.Ids;

/** Đưa mọi sequence vào dải số của cụm (xem {@link Ids}), để ID của hai cụm không bao giờ trùng. */
@Component
public class CellSequences {

    /** Bản sao thiếu vài thay đổi cuối của vùng đã chết. Bỏ qua một đoạn để ID đã đưa cho khách ở đó không bị dùng lại cho thứ khác. */
    private static final long GAP = 1_000;

    private final RegionProperties props;
    private final JdbcClient jdbc;

    CellSequences(RegionProperties props, ObjectProvider<JdbcClient> jdbc) {
        this.props = props;
        this.jdbc = jdbc.getIfAvailable();
    }

    /** Gọi mỗi lần app thấy database trở thành chủ, kể cả lúc khởi động. Gọi thừa thì chỉ tốn thêm một đoạn ID. */
    public void prepare() {
        jdbc.sql("""
                SELECT setval(format('%I.%I', schemaname, sequencename)::regclass, greatest(coalesce(last_value, 0) + ?, ?))
                FROM pg_sequences WHERE schemaname = 'public'""")
                .params(GAP, Ids.firstOf(props.cell())).query((rs, i) -> rs.getLong(1)).list();
    }
}
