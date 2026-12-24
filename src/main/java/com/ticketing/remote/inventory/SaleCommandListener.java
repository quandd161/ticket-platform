package com.ticketing.remote.inventory;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.ticketing.inventory.HoldSettlement;
import com.ticketing.remote.SagaMessages;
import com.ticketing.remote.SagaMessages.Command;
import com.ticketing.remote.SagaMessages.Decision;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Topics;

import tools.jackson.databind.json.JsonMapper;

/**
 * Nhận lệnh từ core. Không cần outbox ở phía này: chết sau khi bán vé mà chưa gửi được câu trả lời thì offset chưa commit, lệnh đến lại,
 * và bán lại một hold đã bán vẫn trả lời "đã bán".
 */
@Component
class SaleCommandListener {

    private final HoldSettlement holds;
    private final KafkaTemplate<String, String> kafka;
    private final Topics topics;
    private final JsonMapper json;

    SaleCommandListener(HoldSettlement holds, KafkaTemplate<String, String> kafka, Topics topics, JsonMapper json) {
        this.holds = holds;
        this.kafka = kafka;
        this.topics = topics;
        this.json = json;
    }

    /** Lỗi khác 404 (DB chết, v3 chưa ghi xong hold) → ném ra → Kafka gửi lại. */
    @KafkaListener(id = "inventory-commands", topics = Topics.PREFIX + SagaMessages.COMMANDS, containerFactory = "sagaListenerFactory")
    void on(String message) {
        Command command = json.readValue(message, Command.class);
        switch (command.type()) {
            case CONFIRM_SALE -> kafka.send(topics.name(SagaMessages.DECISIONS), command.holdId().toString(),
                    json.writeValueAsString(new Decision(command.orderId(), sell(command.holdId())))).join();
            case RELEASE_HOLD -> holds.releaseHold(command.holdId());
            case RETURN_TICKET -> holds.returnTicket(command.ticketId(), command.holdId(), command.seatId());
        }
    }

    private boolean sell(UUID holdId) {
        try {
            return holds.confirmSale(holdId);
        } catch (BusinessException e) {
            if (e.status() == HttpStatus.NOT_FOUND) {
                return false; // hold không còn (v3: sổ cái đã từ chối nó) → hoàn tiền
            }
            throw e;
        }
    }
}
