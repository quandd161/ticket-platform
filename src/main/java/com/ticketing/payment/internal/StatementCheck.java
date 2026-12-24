package com.ticketing.payment.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.ticketing.payment.PayoutLedger;
import com.ticketing.payment.internal.GatewayClient.Payout;
import com.ticketing.payment.internal.GatewayClient.StatementLine;
import com.ticketing.payment.internal.GatewayClient.StatementType;
import com.ticketing.payment.internal.GatewayClient.Txn;
import com.ticketing.payment.internal.StatementRepository.Direction;
import com.ticketing.payment.internal.StatementRepository.Issue;
import com.ticketing.payment.internal.StatementRepository.Ours;
import com.ticketing.payment.internal.StatementRepository.Run;
import com.ticketing.region.RegionProperties;
import com.ticketing.region.Standby;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Đối chiếu sổ của ta với sao kê của cổng thanh toán (ADR-0025). {@link PaymentService#reconcile} chỉ hỏi cổng về những giao dịch ta còn nhớ; ở đây cổng liệt
 * kê mọi khoản, nên thấy được cả khoản ta đã quên, như sau khi chuyển sang một vùng thiếu dữ liệu.
 *
 * <p>So cả bảng chỉ ra nghi vấn. Mỗi nghi vấn được hỏi lại từng cái, xem {@link #look}.
 */
@Service
class StatementCheck {

    private static final Logger log = LoggerFactory.getLogger(StatementCheck.class);
    private static final int PAGE = 1_000;
    private static final int ATTEMPTS = 4;

    private final StatementRepository repo;
    private final PaymentService payments;
    private final PayoutLedger payouts;
    private final GatewayClient gateway;
    private final Standby standby;
    private final PaymentProperties props;
    private final int cell;
    private final Clock clock;
    private final Map<Verdict, AtomicLong> open = new EnumMap<>(Verdict.class);

    StatementCheck(StatementRepository repo, PaymentService payments, PayoutLedger payouts, GatewayClient gateway, Standby standby, PaymentProperties props,
            RegionProperties region, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.payments = payments;
        this.payouts = payouts;
        this.gateway = gateway;
        this.standby = standby;
        this.props = props;
        this.cell = region.cell();
        this.clock = clock;
        for (Verdict v : Verdict.values()) {
            if (v != Verdict.OK && v != Verdict.APPLY) {
                open.put(v, new AtomicLong());
                Gauge.builder("ticketing.payment.issues", open.get(v), AtomicLong::get).tag("kind", v.name()).register(meters);
            }
        }
    }

    /** Việc của một lần chạy, để đếm. */
    private static final class Tally {
        final AtomicInteger applied = new AtomicInteger();
        final AtomicInteger issues = new AtomicInteger();
        final AtomicInteger unverified = new AtomicInteger();
        long otherCells;
        long payouts;
        long paidOut;
    }

    /** Job: bỏ qua nếu instance khác vừa làm. */
    void scheduled() {
        Instant now = clock.instant();
        repo.begin(now.minus(props.statementLookback()), now, props.statementInterval().dividedBy(2))
                .ifPresent(id -> run(id, now.minus(props.statementLookback()), now));
    }

    /** @throws BusinessException {@code 409 check-running}, {@code 503 gateway-unavailable}: không kết luận gì từ một bản sao kê thiếu */
    Run check(Instant from, Instant to) {
        long id = repo.begin(from, to, null).orElseThrow(() -> new BusinessException(HttpStatus.CONFLICT, "check-running", "Another statement check is running"));
        run(id, from, to);
        return repo.run(id);
    }

    private void run(long id, Instant from, Instant to) {
        var tally = new Tally();
        try {
            repo.clearLines();
            readStatement(StatementType.PAYMENT, from, to, id, tally, repo::addLines);
            Set<UUID> suspects = new LinkedHashSet<>(repo.suspects(from, to, clock.instant().minus(Verdict.REFUND_OVERDUE)));
            suspects.addAll(repo.openReferences(Direction.IN)); // khoản đã báo lệch từ trước: giờ có thể đã khớp
            inChunks(suspects, id, chunk -> checkMoneyIn(chunk, tally));

            Set<UUID> notListed = payouts.sentBetween(from, to);
            Set<UUID> toAsk = new HashSet<>(repo.openReferences(Direction.OUT));
            readStatement(StatementType.PAYOUT, from, to, id, tally, page -> {
                var ours = payouts.find(page.stream().map(StatementLine::reference).toList());
                for (StatementLine l : page) {
                    notListed.remove(l.reference());
                    tally.payouts++;
                    tally.paidOut += l.amount();
                    if (Verdict.moneyOut(ours.get(l.reference()), new Payout(l.reference(), 0, l.amount(), l.currency())) != Verdict.OK) {
                        toAsk.add(l.reference());
                    }
                }
            });
            toAsk.addAll(notListed);
            inChunks(toAsk, id, chunk -> checkMoneyOut(chunk, tally));
            repo.finish(id, "DONE", tally.payouts, tally.paidOut, tally.otherCells, tally.applied.get(), tally.issues.get(), tally.unverified.get());
        } catch (RuntimeException e) {
            repo.fail(id);
            throw e;
        } finally {
            refreshGauges();
        }
        if (tally.issues.get() > 0 || tally.unverified.get() > 0) {
            log.error("Gateway statement {} .. {}: {} payments do not match, {} could not be verified. See /api/admin/payment-issues", from, to, tally.issues, tally.unverified);
        }
    }

    private void readStatement(StatementType type, Instant from, Instant to, long run, Tally tally, Consumer<List<StatementLine>> action) {
        UUID after = null;
        List<StatementLine> page;
        do {
            page = patiently(type, from, to, after);
            alive(run);
            if (page.isEmpty()) {
                return;
            }
            after = page.getLast().reference();
            List<StatementLine> mine = page.stream().filter(l -> isMine(l.reference())).toList();
            tally.otherCells += page.size() - mine.size();
            if (!mine.isEmpty()) {
                action.accept(mine);
            }
        } while (page.size() == PAGE);
    }

    /** Thiếu một trang là kết luận sai hàng loạt, nên thử lại; hết lượt thì bỏ cả lần chạy. */
    private List<StatementLine> patiently(StatementType type, Instant from, Instant to, UUID after) {
        for (int attempt = 1;; attempt++) {
            try {
                return gateway.statement(type, from, to, after, PAGE);
            } catch (BusinessException e) {
                if (attempt == ATTEMPTS) {
                    throw e;
                }
                sleep(Duration.ofMillis(200L << attempt));
            }
        }
    }

    /**
     * Các cụm dùng chung tài khoản ở cổng (ADR-0024) nên sao kê có cả khoản của cụm khác: báo chúng là "không biết" thì người trực sẽ hoàn nhầm tiền của đơn
     * đang tốt. Khoản có từ trước khi chia cụm không nói được nó của ai, nên cũng bỏ qua.
     */
    private boolean isMine(UUID reference) {
        return cell == 0 || Ids.cellOf(reference) == cell;
    }

    private void inChunks(Collection<UUID> references, long run, Consumer<List<UUID>> action) {
        var all = new ArrayList<>(references);
        for (int i = 0; i < all.size(); i += props.jobBatchSize()) {
            alive(run);
            action.accept(all.subList(i, Math.min(all.size(), i + props.jobBatchSize())));
        }
    }

    private void alive(long run) {
        if (!repo.heartbeat(run)) {
            throw new IllegalStateException("Statement check " + run + " took too long and was replaced");
        }
    }

    private void checkMoneyIn(List<UUID> references, Tally tally) {
        Map<UUID, Ours> ours = repo.ours(references); // trước khi hỏi cổng
        ask(references, tally, ref -> {
            var seen = look(ours.get(ref), () -> repo.ours(List.of(ref)).get(ref), () -> gateway.find(ref).orElse(null), this::verdict);
            Ours mine = seen.ours();
            Txn txn = seen.theirs();
            Verdict verdict = seen.verdict();
            if (verdict == Verdict.APPLY) {
                payments.applyResult(ref, txn);
                tally.applied.incrementAndGet();
                log.warn("Payment {} was collected but never recorded, applied it now", ref);
                verdict = Verdict.OK;
            }
            conclude(verdict, new Issue(Direction.IN, ref, verdict, mine == null ? null : mine.orderId(), mine == null ? null : mine.money().status().name(),
                    mine == null ? null : mine.money().amount(), mine == null ? null : mine.money().refunded(), txn == null ? null : txn.status().name(),
                    txn == null ? null : txn.amount(), txn == null ? null : txn.refundedAmount(),
                    mine == null ? txn == null ? null : txn.currency() : mine.money().currency(), null, null, null, null, null), tally);
        });
    }

    private record Seen<O, T>(O ours, T theirs, Verdict verdict) {
    }

    /**
     * Hai nơi không đọc được cùng một lúc, nên đọc sổ của ta, hỏi cổng, rồi đọc lại sổ: sổ không đổi thì hai bên đúng là của cùng một thời điểm, còn đổi thì xem
     * lại từ đầu. Nhờ vậy khoản đang chạy dở (khách vừa trả, vừa hoàn xong) không trông như lệch.
     */
    private static <O, T> Seen<O, T> look(O first, Supplier<O> books, Supplier<T> gateway, BiFunction<O, T, Verdict> judge) {
        O mine = first;
        while (true) {
            T theirs = gateway.get();
            Verdict verdict = judge.apply(mine, theirs);
            O now = verdict == Verdict.OK ? mine : books.get();
            if (Objects.equals(mine, now)) {
                return new Seen<>(mine, theirs, verdict);
            }
            mine = now;
        }
    }

    private Verdict verdict(Ours mine, Txn txn) {
        return Verdict.moneyIn(mine == null ? null : mine.money(), txn == null ? null : new Verdict.Theirs(txn.status(), txn.amount(), txn.refundedAmount(), txn.currency()),
                clock.instant());
    }

    private void checkMoneyOut(List<UUID> references, Tally tally) {
        var ours = payouts.find(references);
        ask(references, tally, ref -> {
            var seen = look(ours.get(ref), () -> payouts.find(List.of(ref)).get(ref), () -> gateway.findPayout(ref).orElse(null), Verdict::moneyOut);
            var mine = seen.ours();
            Payout sent = seen.theirs();
            Verdict verdict = seen.verdict();
            conclude(verdict, new Issue(Direction.OUT, ref, verdict, mine == null ? null : ref, mine == null ? null : mine.state().name(),
                    mine == null ? null : mine.amount(), null, sent == null ? null : "SENT", sent == null ? null : sent.amount(), null,
                    mine == null ? sent == null ? null : sent.currency() : mine.currency(), null, null, null, null, null), tally);
        });
    }

    private void conclude(Verdict verdict, Issue issue, Tally tally) {
        if (verdict == Verdict.OK) {
            repo.resolve(issue.direction(), issue.reference(), "GONE", null);
            return;
        }
        tally.issues.incrementAndGet();
        if (repo.open(issue)) {
            log.warn("Payment issue {} {} {}: ours {} {} (refunded {}), gateway {} {} (refunded {})", verdict, issue.direction(), issue.reference(),
                    issue.ourStatus(), issue.ourAmount(), issue.ourRefunded(), issue.gatewayStatus(), issue.gatewayAmount(), issue.gatewayRefunded());
        }
    }

    private void ask(List<UUID> references, Tally tally, Consumer<UUID> question) {
        inParallel(references, ref -> {
            try {
                question.accept(ref);
            } catch (RuntimeException e) {
                tally.unverified.incrementAndGet(); // lần chạy sau hỏi lại
                log.warn("Cannot verify payment {}: {}", ref, e.toString());
            }
        });
    }

    private void inParallel(List<UUID> references, Consumer<UUID> action) {
        try (var workers = Executors.newFixedThreadPool(props.jobConcurrency(), Thread.ofVirtual().factory())) {
            references.forEach(ref -> workers.execute(() -> action.accept(ref)));
        }
    }

    // ---------- người trực xử lý ----------

    record Refunds(List<UUID> refunded, List<Failure> failed) {
    }

    record Failure(UUID reference, String reason) {
    }

    /**
     * Hoàn các khoản lệch đã được người trực duyệt. Không tự động: sổ thiếu có thể vì ta đang nhìn nhầm chỗ (khôi phục nhầm bản sao lưu), và hoàn rồi thì không
     * lấy lại được. Idempotent.
     */
    Refunds refund(List<UUID> references, long admin) {
        standby.awaitCopied(); // vùng chủ cũ đang bị cô lập không biết các đơn mới ở vùng kia, nên khoản nào của họ nó cũng thấy "lạ"
        var refunded = new ArrayList<UUID>();
        var failed = new ArrayList<Failure>();
        inParallel(references.stream().distinct().toList(), ref -> {
            String problem;
            try {
                problem = refundOne(ref, admin);
            } catch (BusinessException e) {
                problem = e.type();
            } catch (RuntimeException e) {
                log.warn("Cannot refund {}", ref, e);
                problem = "internal-error";
            }
            synchronized (refunded) {
                if (problem == null) {
                    refunded.add(ref);
                } else {
                    failed.add(new Failure(ref, problem));
                }
            }
        });
        refreshGauges();
        return new Refunds(refunded, failed);
    }

    /** @return null nếu đã hoàn */
    private String refundOne(UUID ref, long admin) {
        Optional<Issue> issue = repo.issue(Direction.IN, ref);
        if (issue.isEmpty()) {
            return "issue-not-found";
        }
        if ("REFUNDED".equals(issue.get().resolution())) {
            return null;
        }
        if (issue.get().resolvedAt() != null || !issue.get().kind().refundable()) {
            return "not-refundable";
        }
        Ours mine = repo.ours(List.of(ref)).get(ref);
        if (!verdict(mine, gateway.find(ref).orElse(null)).refundable()) {
            return "issue-changed"; // chạy đối chiếu lại rồi quyết định lại
        }
        if (!payments.resendRefunds(ref)) { // khoản hoàn từng phần: chỉ trả đúng những phần đã ghi
            gateway.refundRest(ref);
        }
        repo.resolve(Direction.IN, ref, "REFUNDED", admin);
        log.warn("Admin {} refunded {} ({})", admin, ref, issue.get().kind());
        return null;
    }

    private void refreshGauges() {
        var now = repo.openByKind();
        open.forEach((kind, value) -> value.set(now.getOrDefault(kind, 0L)));
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
