package com.ticketing.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.TestcontainersConfiguration;

/** Instance bị treo giữa transaction không được giữ khoá mãi: các instance khác phải bán tiếp được (ADR-0021). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "DB_IDLE_TRANSACTION_TIMEOUT=700")
class IdleTransactionTests {

    @RestController
    record Failing(RuntimeException e) {

        @GetMapping("/fail")
        void fail() {
            throw e;
        }
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    TransactionTemplate tx;

    @Test
    void frozenInstanceLosesItsLocksAndIsToldToRetry() throws Exception {
        for (boolean commitNext : new boolean[] { true, false }) {
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch thaw = new CountDownLatch(1);
            var frozen = CompletableFuture.supplyAsync(() -> catchThrowable(() -> tx.executeWithoutResult(s -> {
                lock();
                locked.countDown();
                await(thaw);
                if (!commitNext) {
                    lock();
                }
            })));
            await(locked);
            long t0 = System.nanoTime();
            tx.executeWithoutResult(s -> lock()); // instance khác đang chờ đúng khoá đó
            assertThat(System.nanoTime() - t0).isLessThan(TimeUnit.SECONDS.toNanos(5));
            thaw.countDown();

            Throwable e = frozen.get(10, TimeUnit.SECONDS);
            assertThat(e).as("transaction đã bị huỷ thì không được báo là xong").isInstanceOf(RuntimeException.class);
            MockMvcBuilders.standaloneSetup(new Failing((RuntimeException) e)).setControllerAdvice(new ProblemHandler()).build()
                    .perform(get("/fail")).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.title").value("overloaded"));
        }
    }

    private void lock() {
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(77001)").query(Integer.class).single();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
