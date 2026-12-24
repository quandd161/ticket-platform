package com.ticketing.region;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.shared.BusinessException;

/**
 * Chờ dữ liệu có mặt ở vùng kia (ADR-0024). Mọi transaction mặc định <b>không</b> chờ: dòng kho nóng giữ khoá tới lúc COMMIT xong, chờ thêm một vòng mạng
 * giữa hai châu lục thì mỗi giây chỉ bán được vài lượt. Chỉ chờ ngay trước những việc không rút lại được: để khách trả tiền, đưa mã QR, và chuyển tiền ra
 * ngoài.
 *
 * <p>Đây cũng là thứ chặn một vùng chủ cũ đang bị cô lập: không ai xác nhận cho nó, nên nó không làm được các việc trên dù vẫn tưởng mình là chủ.
 */
@Component
public class Standby implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(Standby.class);
    private static final long POLL_MS = 500;

    private final RegionProperties props;
    private final DatabaseRole role;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private volatile boolean reachable = true;
    private volatile boolean stopped;
    private Thread watcher;

    private final Object lock = new Object();
    /** Lượt chờ kế tiếp; null = chưa ai xin. */
    private CompletableFuture<Void> next;
    private boolean flushing;

    Standby(RegionProperties props, DatabaseRole role, ObjectProvider<JdbcClient> jdbc, ObjectProvider<PlatformTransactionManager> txManager) {
        this.props = props;
        this.role = role;
        this.jdbc = jdbc.getIfAvailable();
        this.tx = txManager.getIfAvailable() == null ? null : new TransactionTemplate(txManager.getObject());
        if (props.enabled()) {
            check();
            watcher = Thread.ofVirtual().name("standby-health").start(this::watch);
        }
    }

    /**
     * false: vùng kia không trả lời, nên mọi thứ cần nó đều sẽ chờ vô ích. Vẫn là true khi người vận hành đã cho chạy không cần bản sao
     * ({@code synchronous_standby_names} rỗng).
     */
    public boolean isReachable() {
        return !props.enabled() || reachable && role.isPrimary();
    }

    /**
     * Mọi thứ đã commit trước lời gọi này đều có ở vùng kia khi nó trả về. Gọi ngoài transaction. Nhiều người gọi cùng lúc dùng chung một lượt chờ, nên chỉ
     * tốn một kết nối DB dù có bao nhiêu người.
     */
    public void awaitCopied() {
        if (!props.enabled()) {
            return;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Nothing is committed yet, call this after the transaction");
        }
        requireReachable();
        CompletableFuture<Void> mine;
        synchronized (lock) {
            if (next == null) {
                next = new CompletableFuture<>();
            }
            mine = next;
            if (!flushing) {
                flushing = true;
                Thread.ofVirtual().name("standby-flush").start(this::flushAll);
            }
        }
        try {
            mine.get(props.copyTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            throw unreachable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unreachable();
        }
    }

    /** Transaction đang chạy chỉ commit xong (và người khác chỉ thấy nó) khi vùng kia đã có. Giữ khoá suốt lúc chờ, nên không dùng khi có dòng nóng. */
    public void commitWhenCopied() {
        if (!props.enabled()) {
            return;
        }
        requireReachable();
        jdbc.sql("SET LOCAL synchronous_commit TO on").update();
    }

    private void requireReachable() {
        if (!isReachable()) {
            throw unreachable();
        }
    }

    private static BusinessException unreachable() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "other-region-unreachable",
                "Payments are paused until the other region has a copy of this order, retry shortly");
    }

    private void flushAll() {
        while (true) {
            CompletableFuture<Void> batch;
            synchronized (lock) {
                batch = next;
                next = null;
                if (batch == null) {
                    flushing = false;
                    return;
                }
            }
            try {
                // Commit của một dòng WAL rỗng: Postgres chờ tới khi vùng kia nhận nó, tức là nhận mọi thứ đứng trước nó
                tx.executeWithoutResult(status -> {
                    jdbc.sql("SET LOCAL synchronous_commit TO on").update();
                    jdbc.sql("SELECT pg_logical_emit_message(true, 'copied', '')::text").query(String.class).single();
                });
                batch.complete(null);
            } catch (RuntimeException | Error e) {
                log.warn("The other region did not confirm: {}", e.toString());
                batch.completeExceptionally(e);
            }
        }
    }

    private void watch() {
        while (!stopped) {
            LockSupport.parkNanos(POLL_MS * 1_000_000);
            try {
                check();
            } catch (RuntimeException e) {
                log.debug("Cannot ask for the standby: {}", e.toString());
            }
        }
    }

    /** Postgres tự gạch tên bản sao không trả lời quá {@code wal_sender_timeout}. */
    private void check() {
        boolean now = jdbc.sql("""
                SELECT NOT pg_is_in_recovery() AND (current_setting('synchronous_standby_names') = ''
                       OR EXISTS (SELECT 1 FROM pg_stat_replication WHERE state = 'streaming' AND sync_state IN ('sync', 'quorum')))""")
                .query(Boolean.class).single();
        if (now != reachable && role.isPrimary()) {
            log.warn(now ? "The other region answers again" : "The other region does not answer: payments and new tickets are paused");
        }
        reachable = now;
    }

    @Override
    public void destroy() {
        stopped = true;
        if (watcher != null) {
            LockSupport.unpark(watcher);
        }
    }
}
