package com.ticketing.payment.internal;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import com.ticketing.payment.PayoutLedger;
import com.ticketing.payment.PayoutLedger.State;
import com.ticketing.payment.internal.GatewayClient.TxnStatus;

/** So một khoản tiền trong sổ của ta với cùng khoản đó ở cổng. Phải đọc sổ của ta <b>trước</b> rồi mới hỏi cổng (xem {@link StatementCheck}). */
enum Verdict {
    OK,
    /** Tiền đã về mà ta chưa ghi nhận: áp kết quả như khi nhận webhook. */
    APPLY,
    /** Cổng đã thu (hoặc đã chuyển ra) một khoản mà ta không có trong sổ. */
    UNKNOWN,
    /** Ta ghi là đã thu (đã chuyển) mà cổng không có. */
    MISSING_AT_GATEWAY,
    AMOUNT_MISMATCH,
    /** Ta ghi là đã hoàn, hoặc chờ hoàn quá lâu, mà cổng vẫn giữ tiền của khách. */
    REFUND_NOT_DONE,
    /** Cổng đã trả lại nhiều hơn ta bảo nó trả: khách vẫn giữ vé. */
    REFUNDED_BUT_KEPT,
    /** Khoản đang bị giữ lại mà cổng đã chuyển: lần chuyển trước xong nhưng mất câu trả lời, rồi mới bị giữ. */
    SENT_BUT_WITHHELD;

    /** Job hoàn tiền thử lại mỗi {@code job-interval}; quá chừng này là nó không tự xong được. */
    static final Duration REFUND_OVERDUE = Duration.ofHours(1);

    /**
     * @param refunded        tổng các phần đã hoàn xong của khoản đã nhận
     * @param refundRequested tổng các phần phải hoàn, gồm cả phần chưa gửi sang cổng
     */
    record Ours(Payment.Status status, long amount, String currency, long refunded, long refundRequested, Instant changedAt) {
    }

    record Theirs(TxnStatus status, long amount, long refunded, String currency) {
        private boolean collected() {
            return status == TxnStatus.SUCCEEDED || status == TxnStatus.REFUNDED;
        }
    }

    /** Khách trả tiền cho ta. null = không có. */
    static Verdict moneyIn(Ours ours, Theirs theirs, Instant now) {
        boolean collected = theirs != null && theirs.collected();
        boolean gatewayHoldsIt = collected && theirs.refunded() < theirs.amount();
        if (ours == null) {
            return gatewayHoldsIt ? UNKNOWN : OK;
        }
        if (ours.amount() == 0 && theirs == null) {
            return OK; // voucher giảm hết: không gửi sang cổng
        }
        return switch (ours.status()) {
            case INITIATED, FAILED -> collected && theirs.status() == TxnStatus.SUCCEEDED ? APPLY : OK;
            case RECEIVED, SUCCEEDED -> !collected ? MISSING_AT_GATEWAY
                    : theirs.refunded() > ours.refundRequested() ? REFUNDED_BUT_KEPT
                    : !sameMoney(ours.amount(), ours.currency(), theirs.amount(), theirs.currency()) ? AMOUNT_MISMATCH
                    : theirs.refunded() < (overdue(ours, now) ? ours.refundRequested() : ours.refunded()) ? REFUND_NOT_DONE : OK;
            case REFUND_PENDING -> !collected ? MISSING_AT_GATEWAY : gatewayHoldsIt && overdue(ours, now) ? REFUND_NOT_DONE : OK;
            case REFUNDED -> !collected ? MISSING_AT_GATEWAY : gatewayHoldsIt ? REFUND_NOT_DONE : OK;
        };
    }

    private static boolean overdue(Ours ours, Instant now) {
        return ours.changedAt().isBefore(now.minus(REFUND_OVERDUE));
    }

    /** Ta chuyển tiền cho người bán vé. Khoản đang chờ mà cổng đã chuyển là bình thường: job gọi lại rồi ghi nhận. */
    static Verdict moneyOut(PayoutLedger.Entry ours, GatewayClient.Payout sent) {
        if (sent == null) {
            return ours != null && ours.state() == State.SENT ? MISSING_AT_GATEWAY : OK;
        }
        if (ours == null) {
            return UNKNOWN;
        }
        if (ours.state() == State.WITHHELD) {
            return SENT_BUT_WITHHELD;
        }
        return sameMoney(ours.amount(), ours.currency(), sent.amount(), sent.currency()) ? OK : AMOUNT_MISMATCH;
    }

    private static boolean sameMoney(long amount, String currency, long other, String otherCurrency) {
        return amount == other && Objects.equals(currency, otherCurrency);
    }

    /** Hoàn được từ xa mà không cần biết khách là ai: cổng trả về đúng nơi tiền đã đi ra. */
    boolean refundable() {
        return this == UNKNOWN || this == REFUND_NOT_DONE;
    }
}
