package com.ticketing.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpMethod;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;
import com.ticketing.payment.internal.PaymentRepository.Refund;

/** Thứ tự khoá luôn là khoản tiền trước, lệnh hoàn sau. */
class RefundLockTests extends SaleFlowTest {

    @Autowired
    PaymentRepository repo;
    @Autowired
    TransactionTemplate tx;

    /** Khách bấm trả vé hai lần, bản thứ hai ghi trùng lệnh hoàn đúng lúc job đang ghi nhận lệnh đó đã gửi xong: chỉ là trùng, không phải deadlock. */
    @Test
    void aRepeatedRefundWhileTheFirstIsBeingConfirmedIsOnlyADuplicate() throws Exception {
        UUID order = order(hold(USER, 1), USER);
        call(HttpMethod.POST, "/api/orders/" + order + "/payments", USER, "-", null);
        // Ở cổng thì chưa ai trả tiền, nên job thật không gửi được lệnh hoàn này và không chen vào test
        UUID payment = jdbc.sql("UPDATE payment SET status = 'SUCCEEDED' WHERE order_id = ? RETURNING id").param(order).query(UUID.class).single();
        var refund = new Refund(UUID.randomUUID(), payment, USER, 1_000, "ticket-returned", Instant.now());
        tx.executeWithoutResult(s -> repo.requestRefunds(List.of(refund)));

        var confirmed = new CompletableFuture<Boolean>();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            assertThat(repo.lockAccepted(List.of(order))).hasSize(1);
            int me = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            confirmed.completeAsync(() -> tx.execute(job -> repo.refundSent(refund)));
            await("the job waits for the payment", () -> jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid))")
                    .param(me).query(Integer.class).single() > 0);
            repo.requestRefunds(List.of(refund));
        })).isInstanceOf(DuplicateKeyException.class);

        assertThat(confirmed.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(jdbc.sql("SELECT refund_requested || ' ' || refunded FROM payment WHERE id = ?").param(payment).query(String.class).single()).isEqualTo("1000 1000");
    }
}
