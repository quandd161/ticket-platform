package com.ticketing.remote;

import java.util.UUID;

/** Message giữa core và inventory. Key Kafka luôn là holdId, nên các lệnh của một hold đến theo thứ tự. */
public final class SagaMessages {

    public static final String COMMANDS = "inventory.commands";
    public static final String DECISIONS = "inventory.sale-decisions";

    public record Command(Type type, UUID orderId, UUID holdId) {

        public enum Type {
            CONFIRM_SALE, RELEASE_HOLD
        }
    }

    /** Trả lời cho CONFIRM_SALE. */
    public record Decision(UUID orderId, boolean sold) {
    }

    private SagaMessages() {
    }
}
