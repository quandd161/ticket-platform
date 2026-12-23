package com.ticketing.remote.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.ticketing.payment.PaymentApi;
import com.ticketing.remote.SagaMessages;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Topics;

import tools.jackson.databind.json.JsonMapper;

/** Inventory đã trả lời: chốt đơn và tiền. Nhận trùng thì không đổi gì. */
@Component
class SaleDecisionListener {

    private static final Logger log = LoggerFactory.getLogger(SaleDecisionListener.class);

    private final PaymentApi payments;
    private final JsonMapper json;

    SaleDecisionListener(PaymentApi payments, JsonMapper json) {
        this.payments = payments;
        this.json = json;
    }

    @KafkaListener(id = "core-sale-decisions", topics = Topics.PREFIX + SagaMessages.DECISIONS, containerFactory = "sagaListenerFactory")
    void on(String message) {
        var decision = json.readValue(message, SagaMessages.Decision.class);
        try {
            payments.saleDecided(decision.orderId(), decision.sold());
        } catch (BusinessException e) {
            // Đơn không còn, hoặc chưa trả tiền: chỉ gặp khi DB core vừa lùi về bản sao lưu cũ. Thử lại cũng vậy, mà lại chặn các đơn sau.
            log.error("Ignored sale decision {}: {}", decision, e.getMessage());
        }
    }
}
