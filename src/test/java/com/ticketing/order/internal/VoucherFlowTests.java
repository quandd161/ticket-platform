package com.ticketing.order.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;
import com.ticketing.order.OrderApi.PaymentOutcome;
import com.ticketing.promotion.PromotionApi;

/** Voucher từ lúc checkout tới khi đơn trả tiền, huỷ hoặc hết hạn. */
@SuppressWarnings({ "rawtypes" })
class VoucherFlowTests extends SaleFlowTest {

    @Autowired
    PromotionApi promotion;
    @Autowired
    TransactionTemplate tx;

    private String voucher(Map<String, Object> overrides) {
        String code = "V-" + UUID.randomUUID().toString().substring(0, 13).toUpperCase();
        var body = new HashMap<String, Object>(Map.of("code", code, "total", 10, "startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(600).toString()));
        if (!overrides.containsKey("amountOff")) {
            body.put("percentOff", 10);
        }
        body.putAll(overrides);
        assertThat(admin("/api/admin/vouchers", body)).containsEntry("code", code);
        return code;
    }

    private int remaining(String code) {
        return (int) http.get().uri("/api/admin/vouchers/" + code).retrieve().body(Map.class).get("remaining");
    }

    private ResponseEntity<Map> checkoutWith(String code, UUID holdId, long user) {
        return call(HttpMethod.POST, "/api/holds/" + holdId + "/checkout", user, UUID.randomUUID().toString(), Map.of("voucherCode", code));
    }

    private static UUID orderId(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("orderId"));
    }

    private void assertAmounts(ResponseEntity<Map> res, long discount, long total) {
        assertThat(((Number) res.getBody().get("discountAmount")).longValue()).isEqualTo(discount);
        assertThat(((Number) res.getBody().get("totalAmount")).longValue()).isEqualTo(total);
    }

    @Test
    void discountsTheOrderAndTheAmountToPay() {
        String code = voucher(Map.of());
        var res = checkoutWith(code.toLowerCase(), hold(USER, 2), USER); // gõ thường vẫn được
        assertAmounts(res, PRICE / 5, 2 * PRICE - PRICE / 5);
        assertThat(orders.startPayment(orderId(res), USER).amount()).isEqualTo(2 * PRICE - PRICE / 5);

        assertAmounts(checkoutWith(voucher(Map.of("percentOff", 50, "maxDiscount", 100_000)), hold(2, 1), 2), 100_000, PRICE - 100_000);
        assertAmounts(checkoutWith(voucher(Map.of("amountOff", 70_000)), hold(3, 1), 3), 70_000, PRICE - 70_000);
        assertAmounts(checkoutWith(voucher(Map.of("amountOff", 99 * PRICE)), hold(4, 1), 4), PRICE, 0); // không giảm quá giá trị đơn
        awaitConsistent(CAPACITY - 5);
    }

    @Test
    void rejectedVoucherLeavesTheHoldUsable() {
        UUID holdId = hold(USER, 1);
        assertProblem(checkoutWith("NO-SUCH-CODE", holdId, USER), 422, "voucher-invalid");
        assertProblem(checkoutWith(voucher(Map.of("startsAt", Instant.now().plusSeconds(300).toString())), holdId, USER), 422, "voucher-invalid");
        assertProblem(checkoutWith(voucher(Map.of("startsAt", Instant.now().minusSeconds(300).toString(), "endsAt",
                Instant.now().minusSeconds(1).toString())), holdId, USER), 422, "voucher-invalid");
        // Bị từ chối trước khi gắn với đơn: hold vẫn huỷ được
        assertThat(call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, "unused", null).getStatusCode().value()).isEqualTo(204);

        UUID other = hold(USER, 1);
        assertProblem(checkoutWith(voucher(Map.of("performanceId", perf + 1)), other, USER), 422, "voucher-invalid");
        String minimum = voucher(Map.of("minOrderAmount", PRICE + 1));
        assertProblem(checkoutWith(minimum, other, USER), 422, "voucher-invalid");
        assertThat(remaining(minimum)).isEqualTo(10);
        assertThat(checkout(other, USER, UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(201); // mua không cần mã
        awaitConsistent(CAPACITY - 1);
    }

    @Test
    void neverRedeemsMoreThanTheTotal() throws Exception {
        String code = voucher(Map.of("total", 7));
        var statuses = new ConcurrentLinkedQueue<Integer>();
        var holds = java.util.stream.IntStream.range(0, 40).mapToObj(i -> hold(100 + i, 1)).toList();
        concurrently(i -> statuses.add(checkoutWith(code, holds.get(i), 100 + i).getStatusCode().value()), 40);
        assertThat(statuses).filteredOn(s -> s == 201).hasSize(7);
        assertThat(statuses).filteredOn(s -> s == 409).hasSize(33);
        assertThat(remaining(code)).isZero();
        awaitConsistent(CAPACITY - 40);
    }

    @Test
    void oneUsePerUserEvenWithParallelOrders() throws Exception {
        String code = voucher(Map.of());
        var holds = List.of(hold(USER, 1), hold(USER, 1), hold(USER, 1));
        var statuses = new ConcurrentLinkedQueue<Integer>();
        concurrently(i -> statuses.add(checkoutWith(code, holds.get(i), USER).getStatusCode().value()), 3);
        assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409);
        assertThat(remaining(code)).isEqualTo(9);

        // Cùng một hold, bấm nhiều lần: một đơn, một lượt
        String second = voucher(Map.of());
        UUID holdId = hold(2, 1);
        concurrently(i -> {
            assertThat(checkoutWith(second, holdId, 2).getStatusCode().value()).isIn(200, 201);
            return null;
        }, 10);
        assertThat(remaining(second)).isEqualTo(9);
        awaitConsistent(CAPACITY - 4);
    }

    @Test
    void closedOrdersGiveTheUseBack() throws Exception {
        String code = voucher(Map.of("total", 1));
        UUID cancelled = orderId(checkoutWith(code, hold(USER, 1), USER));
        assertThat(remaining(code)).isZero();
        concurrently(i -> cancel(cancelled, USER), 5);
        assertThat(remaining(code)).isEqualTo(1);

        UUID unpaid = orderId(checkoutWith(code, hold(USER, 1), USER)); // chính user đó dùng lại được
        expiredSince(unpaid, Duration.ofSeconds(1));
        await("expired", () -> orderStatus(unpaid).equals("EXPIRED"));
        assertThat(remaining(code)).isEqualTo(1);

        UUID abandoned = orderId(checkoutWith(code, hold(USER, 1), USER)); // đang trả tiền thì bỏ
        orders.startPayment(abandoned, USER);
        expiredSince(abandoned, Duration.ofMinutes(3));
        await("expired", () -> orderStatus(abandoned).equals("EXPIRED"));
        assertThat(orders.paymentSucceeded(abandoned)).isEqualTo(PaymentOutcome.TOO_LATE);
        assertThat(remaining(code)).isEqualTo(1);

        UUID paid = orderId(checkoutWith(code, hold(USER, 1), USER));
        orders.startPayment(paid, USER);
        assertThat(orders.paymentSucceeded(paid)).isEqualTo(PaymentOutcome.PAID);
        assertThat(remaining(code)).isZero();
        awaitConsistent(CAPACITY - 1);
    }

    /** Tiền về nhưng vé đã bị thu hồi: đơn đóng ngay lúc đó, không qua sweeper. */
    @Test
    void theUseComesBackWhenTheTicketsAreGoneAtPayment() {
        String code = voucher(Map.of("total", 1));
        UUID holdId = hold(USER, 1);
        UUID id = orderId(checkoutWith(code, holdId, USER));
        orders.startPayment(id, USER);
        settlement.releaseHold(holdId);
        assertThat(orders.paymentSucceeded(id)).isEqualTo(PaymentOutcome.TOO_LATE);
        assertThat(remaining(code)).isEqualTo(1);
        awaitConsistent(CAPACITY);
    }

    @Test
    void releasingTwiceGivesBackOneUse() {
        String code = voucher(Map.of());
        checkoutWith(code, hold(2, 1), 2);
        UUID id = orderId(checkoutWith(code, hold(USER, 1), USER));
        cancel(id, USER);
        tx.executeWithoutResult(s -> promotion.release(List.of(id, id)));
        assertThat(remaining(code)).isEqualTo(9);
    }

    /** Hai lô đóng đơn trả lượt cho cùng các voucher, theo thứ tự ngược nhau, trong lúc có người dùng tiếp. */
    @Test
    void releasingAndRedeemingTogetherKeepsTheCount() throws Exception {
        List<String> codes = List.of(voucher(Map.of("total", 100)), voucher(Map.of("total", 100)), voucher(Map.of("total", 100)));
        concurrently(i -> {
            UUID id = orderId(checkoutWith(codes.get(i % 3), hold(200 + i, 1), 200 + i));
            if (i % 2 == 0) {
                cancel(id, 200 + i);
            } else if (i % 5 == 0) {
                expiredSince(id, Duration.ofSeconds(1));
                await("expired", () -> "EXPIRED".equals(call(HttpMethod.GET, "/api/orders/" + id, 200 + i, "unused", null).getBody().get("status")));
            }
            return null;
        }, 60);
        // 30 huỷ, 6 hết hạn (5, 15, 25, 35, 45, 55), 24 còn sống
        assertThat(codes.stream().mapToInt(c -> 100 - remaining(c)).sum()).isEqualTo(24);
        awaitConsistent(CAPACITY - 24);
    }
}
