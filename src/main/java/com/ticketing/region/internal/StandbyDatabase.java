package com.ticketing.region.internal;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

public final class StandbyDatabase {

    private StandbyDatabase() {
    }

    /** true = bản sao, chỉ đọc được. */
    public static boolean is(DataSource db) {
        try (Connection c = db.getConnection(); var s = c.createStatement(); var rs = s.executeQuery("SELECT pg_is_in_recovery()")) {
            rs.next();
            return rs.getBoolean(1);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot reach the database", e);
        }
    }
}
