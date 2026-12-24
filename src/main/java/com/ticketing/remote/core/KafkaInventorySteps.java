package com.ticketing.remote.core;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.ticketing.order.InventorySteps;
import com.ticketing.remote.SagaMessages;
import com.ticketing.remote.SagaMessages.Command;

import tools.jackson.databind.json.JsonMapper;

/** Core → inventory: ghi lệnh vào outbox trong cùng transaction với đơn. */
@Component
class KafkaInventorySteps implements InventorySteps {

    private final Outbox outbox;
    private final JsonMapper json;

    KafkaInventorySteps(Outbox outbox, JsonMapper json) {
        this.outbox = outbox;
        this.json = json;
    }

    @Override
    public Answer confirmSale(UUID orderId, UUID holdId) {
        send(new Command(Command.Type.CONFIRM_SALE, orderId, holdId, null, null));
        return Answer.LATER;
    }

    @Override
    public void releaseWithOrder(UUID holdId) {
        send(new Command(Command.Type.RELEASE_HOLD, null, holdId, null, null));
    }

    @Override
    public void releaseAfterOrder(UUID holdId) {
        // đã nằm trong outbox
    }

    @Override
    public void returnTicket(UUID ticketId, UUID holdId, Long seatId) {
        send(new Command(Command.Type.RETURN_TICKET, null, holdId, ticketId, seatId));
    }

    /** Lệnh bán chỉ được gửi khi đơn đã CONFIRMING, nên vé không thể được bán mà đơn không biết. */
    @Override
    public boolean soldWithoutOrder(UUID holdId) {
        return false;
    }

    private void send(Command command) {
        outbox.add(SagaMessages.COMMANDS, "hold", command.holdId(), json.writeValueAsString(command));
    }
}
