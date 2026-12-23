package com.ticketing.order.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import com.ticketing.SaleFlowTest;
import com.ticketing.order.OrderApi.PaymentOutcome;
import com.ticketing.shared.BusinessException;

/** Luồng đơn: hold → checkout → thanh toán / huỷ / hết hạn. Chạy trên chiến lược mặc định và v3 (lớp con). */
abstract class OrderFlowTests extends SaleFlowTest {

    // ---------- checkout ----------

    @Test
    void checkoutPricesTheHoldAndIsIdempotent() {
        UUID holdId = hold(USER, 3);
        var first = checkout(holdId, USER, "co-" + holdId);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getBody()).containsEntry("status", "RESERVED").containsEntry("currency", "VND");
        assertThat(((Number) first.getBody().get("totalAmount")).longValue()).isEqualTo(3 * PRICE);

        var replay = checkout(holdId, USER, "co-" + holdId);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        var otherKey = checkout(holdId, USER, "co2-" + holdId); // tải lại trang: vẫn là đơn đó
        assertThat(otherKey.getStatusCode().value()).isEqualTo(200);
        assertThat(Set.of(first.getBody().get("orderId"))).contains(replay.getBody().get("orderId"),
                otherKey.getBody().get("orderId"));

        assertProblem(checkout(hold(USER, 1), USER, "co-" + holdId), 409, "idempotency-key-reused");
        assertProblem(checkout(holdId, 2, "co-other-user"), 404, "not-found");
    }

    @Test
    void holdInCheckoutCanOnlyBeGivenBackByCancellingTheOrder() {
        UUID holdId = hold(USER, 4);
        UUID orderId = order(holdId, USER);
        assertProblem(call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, "unused", null), 409, "hold-in-checkout");
        assertProblem(cancel(orderId, 2), 404, "not-found");

        assertThat(cancel(orderId, USER).getBody()).containsEntry("status", "CANCELLED");
        assertThat(cancel(orderId, USER).getStatusCode().value()).isEqualTo(200);
        assertThat(holdStatus(holdId, USER)).isEqualTo("RELEASED");
        hold(USER, 4); // quota cũng được trả
        awaitConsistent(CAPACITY - 4);
        assertThatThrownBy(() -> orders.startPayment(orderId, USER)).isInstanceOf(BusinessException.class);
    }

    @Test
    void endedHoldCannotBeCheckedOut() {
        UUID holdId = hold(USER, 1);
        call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, "unused", null);
        assertProblem(checkout(holdId, USER, "ended-" + holdId), 410, "hold-expired");
    }

    /** Checkout song song với huỷ hold: hoặc có đúng một đơn và vé còn giữ, hoặc vé đã trả và không có đơn nào. */
    @Test
    void parallelCheckoutsAndReleaseLeaveNoOrderWithoutTickets() throws Exception {
        for (int round = 0; round < 15; round++) {
            long user = 100 + round;
            UUID holdId = hold(user, 1);
            Set<Object> orderIds = ConcurrentHashMap.newKeySet();
            Set<Integer> statuses = ConcurrentHashMap.newKeySet();
            concurrently(i -> {
                if (i % 4 == 3) {
                    return call(HttpMethod.DELETE, "/api/holds/" + holdId, user, "unused", null).getStatusCode().value();
                }
                var res = checkout(holdId, user, "race-" + holdId + "-" + i);
                statuses.add(res.getStatusCode().value());
                if (res.getStatusCode().is2xxSuccessful()) {
                    orderIds.add(res.getBody().get("orderId"));
                }
                return null;
            }, 8);
            if (holdStatus(holdId, user).equals("ACTIVE")) {
                assertThat(orderIds).hasSize(1);
                assertThat(statuses).isSubsetOf(200, 201);
            } else {
                assertThat(orderIds).isEmpty();
                assertThat(statuses).containsOnly(410);
            }
        }
    }

    // ---------- thanh toán ----------

    @Test
    void paidOrderSellsTheTicketsOnce() {
        UUID holdId = hold(USER, 2);
        UUID orderId = payingOrder(holdId, USER);
        assertThat(orders.startPayment(orderId, USER).amount()).isEqualTo(2 * PRICE); // gọi lại không hỏng
        assertProblem(cancel(orderId, USER), 409, "payment-in-progress");

        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID); // webhook trùng
        orders.paymentFailed(orderId); // thông báo thất bại đến muộn không phá đơn đã trả tiền
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        assertThat(holdStatus(holdId, USER)).isEqualTo("CONVERTED");
        assertProblem(cancel(orderId, USER), 409, "order-not-cancellable");

        expiredSince(orderId, Duration.ofMinutes(10)); // vé đã bán không bị sweeper thu hồi
        sleep(600);
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        awaitConsistent(CAPACITY - 2);
    }

    @Test
    void failedPaymentCanBeRetriedOrCancelled() {
        UUID orderId = payingOrder(hold(USER, 1), USER);
        orders.paymentFailed(orderId);
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_FAILED");
        orders.startPayment(orderId, USER);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);

        UUID second = payingOrder(hold(USER, 1), USER);
        orders.paymentFailed(second);
        assertThat(cancel(second, USER).getBody()).containsEntry("status", "CANCELLED");
        assertThat(orders.paymentSucceeded(second)).isEqualTo(PaymentOutcome.TOO_LATE); // tiền về sau khi huỷ
        awaitConsistent(CAPACITY - 1);
    }

    // ---------- hết hạn ----------

    @Test
    void unpaidOrderExpiresWithItsHold() {
        UUID holdId = hold(USER, 2);
        UUID orderId = order(holdId, USER);
        expiredSince(orderId, Duration.ofSeconds(1));
        await("order expired", () -> orderStatus(orderId).equals("EXPIRED"));
        assertThatThrownBy(() -> orders.startPayment(orderId, USER))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.type()).isEqualTo("order-expired"));
        awaitConsistent(CAPACITY);
    }

    @Test
    void ticketsAreKeptDuringPaymentGraceAndGivenBackAfterIt() {
        UUID holdId = hold(USER, 1);
        UUID orderId = payingOrder(holdId, USER);
        expiredSince(orderId, Duration.ofSeconds(90));
        sleep(1_000); // nhiều vòng sweeper
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_PROCESSING");
        assertThat(holdStatus(holdId, USER)).isEqualTo("ACTIVE");

        UUID paidInGrace = payingOrder(hold(USER, 1), USER);
        expiredSince(paidInGrace, Duration.ofSeconds(90));
        assertThat(orders.paymentSucceeded(paidInGrace)).isEqualTo(PaymentOutcome.PAID);

        expiredSince(orderId, Duration.ofSeconds(121));
        await("order expired", () -> orderStatus(orderId).equals("EXPIRED"));
        awaitConsistent(CAPACITY - 1);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.TOO_LATE);
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");
    }

    /** Tiền về đúng lúc đơn hết hạn. Kết quả trả cho payment phải khớp trạng thái đơn, nếu không sẽ hoàn nhầm tiền. */
    @Test
    void paymentRacingWithExpiryAgreesWithOrderStatus() throws Exception {
        UUID[] ids = new UUID[24];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = order(hold(200 + i, 1), 200 + i);
            orders.startPayment(ids[i], 200 + i);
        }
        awaitConsistentLedger();
        Map<UUID, Set<PaymentOutcome>> outcomes = new ConcurrentHashMap<>();
        concurrently(i -> {
            UUID id = ids[i / 3];
            if (i % 3 == 0) {
                expiredSince(id, Duration.ofMinutes(3));
            } else {
                Thread.sleep(i * 7L % 400); // rải quanh các vòng sweeper 200ms
                outcomes.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet()).add(orders.paymentSucceeded(id));
            }
            return null;
        }, ids.length * 3);
        int paid = 0;
        for (UUID id : ids) {
            assertThat(outcomes.get(id)).hasSize(1); // hai webhook của một đơn nhận cùng kết quả
            boolean ok = outcomes.get(id).contains(PaymentOutcome.PAID);
            String status = jdbc.sql("SELECT status FROM orders WHERE id = ?").param(id).query(String.class).single();
            assertThat(status).isEqualTo(ok ? "PAID" : "EXPIRED");
            paid += ok ? 1 : 0;
        }
        awaitConsistent(CAPACITY - paid);
    }

    /** Vé đã chuyển sang bán nhưng bước ghi PAID bị mất (v3: Redis xong, commit DB hỏng) → sweeper hoàn tất đơn. */
    @Test
    void soldTicketsWithUnfinishedOrderAreCompletedInsteadOfExpired() {
        UUID holdId = hold(USER, 1);
        UUID orderId = payingOrder(holdId, USER);
        assertThat(settlement.confirmSale(holdId)).isTrue();
        expiredSince(orderId, Duration.ofMinutes(3));
        await("order completed", () -> orderStatus(orderId).equals("PAID"));
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);
        awaitConsistent(CAPACITY - 1);
    }
}
