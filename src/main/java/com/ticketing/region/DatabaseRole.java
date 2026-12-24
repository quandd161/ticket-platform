package com.ticketing.region;

import java.util.concurrent.locks.LockSupport;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Component;

import com.ticketing.region.internal.CellSequences;
import com.ticketing.region.internal.StandbyDatabase;

/**
 * App là chủ hay bản sao tuỳ theo database nó đang nối, không theo cấu hình: script chuyển vùng chỉ cần nâng database lên làm chủ, app tự đổi vai trong
 * khoảng nửa giây.
 */
@Component
@DependsOnDatabaseInitialization
public class DatabaseRole implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DatabaseRole.class);
    private static final long POLL_MS = 500;

    private final DataSource db;
    private final CellSequences sequences;
    private volatile boolean primary = true;
    private volatile boolean stopped;
    private Thread watcher;

    DatabaseRole(RegionProperties props, ObjectProvider<DataSource> db, CellSequences sequences) {
        this.db = db.getIfAvailable();
        this.sequences = sequences;
        if (props.enabled()) {
            primary = false;
            check();
            watcher = Thread.ofVirtual().name("database-role").start(this::watch);
        }
    }

    /** true khi chỉ có một vùng. */
    public boolean isPrimary() {
        return primary;
    }

    private void watch() {
        while (!stopped) {
            LockSupport.parkNanos(POLL_MS * 1_000_000);
            try {
                check();
            } catch (RuntimeException e) {
                log.debug("Cannot ask the database for its role, keeping primary={}: {}", primary, e.toString());
            }
        }
    }

    private void check() {
        boolean now = !StandbyDatabase.is(db);
        if (now && !primary) {
            sequences.prepare(); // trước khi ai kịp tạo ID
        }
        if (now != primary) {
            log.warn("This database is now {}", now ? "the primary: accepting writes and running jobs" : "a standby: read only");
            primary = now;
        }
    }

    @Override
    public void destroy() {
        stopped = true;
        if (watcher != null) {
            LockSupport.unpark(watcher);
        }
    }
}
