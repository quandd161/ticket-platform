package com.ticketing.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.ticketing.payment.PayoutLedger.Entry;
import com.ticketing.payment.PayoutLedger.State;
import com.ticketing.payment.internal.GatewayClient.Payout;
import com.ticketing.payment.internal.GatewayClient.TxnStatus;
import com.ticketing.payment.internal.Verdict.Ours;
import com.ticketing.payment.internal.Verdict.Theirs;

class VerdictTests {

    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

    private static Ours ours(String status, Duration age) {
        return status.equals("-") ? null : new Ours(Payment.Status.valueOf(status), 100, "VND", 0, 0, NOW.minus(age));
    }

    private static Theirs theirs(String status) {
        return status.equals("-") ? null : new Theirs(TxnStatus.valueOf(status), 100, status.equals("REFUNDED") ? 100 : 0, "VND");
    }

    @ParameterizedTest
    @CsvSource({
            // ta | cổng: không có, chưa trả, hỏng, hết hạn, đã thu, đã hoàn
            "-,              OK, OK, OK, OK, UNKNOWN, OK",
            "INITIATED,      OK, OK, OK, OK, APPLY, OK",
            "FAILED,         OK, OK, OK, OK, APPLY, OK",
            "RECEIVED,       MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, OK, REFUNDED_BUT_KEPT",
            "SUCCEEDED,      MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, OK, REFUNDED_BUT_KEPT",
            "REFUND_PENDING, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, OK, OK",
            "REFUNDED,       MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, MISSING_AT_GATEWAY, REFUND_NOT_DONE, OK" })
    void everyPairOfStatesHasOneVerdict(String ours, Verdict none, Verdict pending, Verdict failed, Verdict expired, Verdict collected, Verdict refunded) {
        String[] gateway = { "-", "PENDING", "FAILED", "EXPIRED", "SUCCEEDED", "REFUNDED" };
        Verdict[] expected = { none, pending, failed, expired, collected, refunded };
        for (int i = 0; i < gateway.length; i++) {
            assertThat(Verdict.moneyIn(ours(ours, Duration.ZERO), theirs(gateway[i]), NOW)).as("%s / %s", ours, gateway[i]).isEqualTo(expected[i]);
        }
    }

    @Test
    void aRefundMayTakeAWhileButNotForever() {
        assertThat(Verdict.moneyIn(ours("REFUND_PENDING", Duration.ofMinutes(59)), theirs("SUCCEEDED"), NOW)).isEqualTo(Verdict.OK);
        assertThat(Verdict.moneyIn(ours("REFUND_PENDING", Duration.ofMinutes(61)), theirs("SUCCEEDED"), NOW)).isEqualTo(Verdict.REFUND_NOT_DONE);
    }

    @ParameterizedTest
    @CsvSource({
            // đã hoàn xong, phải hoàn (theo sổ ta) | cổng đã hoàn | mới ghi, ghi đã hơn một giờ
            "0, 0, 0,     OK, OK",
            "0, 0, 1,     REFUNDED_BUT_KEPT, REFUNDED_BUT_KEPT",
            "0, 40, 0,    OK, REFUND_NOT_DONE",
            "0, 40, 40,   OK, OK",
            "30, 40, 29,  REFUND_NOT_DONE, REFUND_NOT_DONE",
            "30, 40, 30,  OK, REFUND_NOT_DONE",
            "30, 40, 41,  REFUNDED_BUT_KEPT, REFUNDED_BUT_KEPT",
            "0, 100, 100, OK, OK" })
    void partialRefundsStayBetweenWhatIsDoneAndWhatWasAsked(long done, long asked, long atGateway, Verdict recent, Verdict old) {
        var theirs = new Theirs(atGateway == 100 ? TxnStatus.REFUNDED : TxnStatus.SUCCEEDED, 100, atGateway, "VND");
        assertThat(Verdict.moneyIn(new Ours(Payment.Status.SUCCEEDED, 100, "VND", done, asked, NOW.minus(Duration.ofMinutes(59))), theirs, NOW)).isEqualTo(recent);
        assertThat(Verdict.moneyIn(new Ours(Payment.Status.SUCCEEDED, 100, "VND", done, asked, NOW.minus(Duration.ofMinutes(61))), theirs, NOW)).isEqualTo(old);
    }

    @Test
    void aFreeOrderIsNeverAnIssue() { // voucher giảm hết: cổng "đã thu" 0 đồng
        var free = new Theirs(TxnStatus.SUCCEEDED, 0, 0, "VND");
        for (var status : List.of(Payment.Status.SUCCEEDED, Payment.Status.REFUNDED)) {
            assertThat(Verdict.moneyIn(new Ours(status, 0, "VND", 0, 0, NOW), free, NOW)).as("%s", status).isEqualTo(Verdict.OK);
            assertThat(Verdict.moneyIn(new Ours(status, 0, "VND", 0, 0, NOW), null, NOW)).as("%s, không qua cổng", status).isEqualTo(Verdict.OK);
        }
    }

    @Test
    void amountAndCurrencyMustMatch() {
        var ours = ours("SUCCEEDED", Duration.ZERO);
        assertThat(Verdict.moneyIn(ours, new Theirs(TxnStatus.SUCCEEDED, 99, 0, "VND"), NOW)).isEqualTo(Verdict.AMOUNT_MISMATCH);
        assertThat(Verdict.moneyIn(ours, new Theirs(TxnStatus.SUCCEEDED, 100, 0, "USD"), NOW)).isEqualTo(Verdict.AMOUNT_MISMATCH);
        assertThat(Verdict.moneyOut(new Entry(State.SENT, 100, "VND"), new Payout(UUID.randomUUID(), 1, 101, "VND"))).isEqualTo(Verdict.AMOUNT_MISMATCH);
    }

    @Test
    void moneyOut() {
        var sent = new Payout(UUID.randomUUID(), 1, 100, "VND");
        assertThat(Verdict.moneyOut(null, sent)).isEqualTo(Verdict.UNKNOWN);
        assertThat(Verdict.moneyOut(null, null)).isEqualTo(Verdict.OK);
        assertThat(Verdict.moneyOut(new Entry(State.SENT, 100, "VND"), sent)).isEqualTo(Verdict.OK);
        assertThat(Verdict.moneyOut(new Entry(State.SENT, 100, "VND"), null)).isEqualTo(Verdict.MISSING_AT_GATEWAY);
        assertThat(Verdict.moneyOut(new Entry(State.WAITING, 100, "VND"), sent)).as("job sẽ gọi lại rồi ghi nhận").isEqualTo(Verdict.OK);
        assertThat(Verdict.moneyOut(new Entry(State.WAITING, 100, "VND"), null)).isEqualTo(Verdict.OK);
        assertThat(Verdict.moneyOut(new Entry(State.WITHHELD, 100, "VND"), sent)).isEqualTo(Verdict.SENT_BUT_WITHHELD);
        assertThat(Verdict.moneyOut(new Entry(State.WITHHELD, 100, "VND"), null)).isEqualTo(Verdict.OK);
    }
}
