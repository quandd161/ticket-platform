package com.ticketing.ticketing.internal;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.region.Standby;
import com.ticketing.shared.Ids;
import com.ticketing.ticketing.TicketingApi;

/** Đổi chủ vé (ADR-0022). Không sửa dòng cũ mà chết vé cũ, sinh vé mới: người bán đang cầm mã cũ trong máy. */
@Service
class TicketTransfer implements TicketingApi {

    private final TicketRepository repo;
    private final TicketSigner signer;
    private final Standby standby;

    TicketTransfer(TicketRepository repo, TicketSigner signer, Standby standby) {
        this.repo = repo;
        this.signer = signer;
        this.standby = standby;
    }

    @Override
    public Optional<OwnedTicket> owned(UUID ticketId, long userId) {
        return repo.owned(ticketId, userId);
    }

    /** Tranh với lượt quét ở cổng trên cùng dòng vé: ai tới trước thì thắng, không bao giờ cả hai. */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> reissue(UUID ticketId, long from, long to) {
        return replace(ticketId, from, to, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> gift(UUID ticketId, long from, long to) {
        return replace(ticketId, from, to, true);
    }

    private Optional<UUID> replace(UUID ticketId, long from, long to, boolean gift) {
        return repo.retire(ticketId, from).map(old -> {
            standby.commitWhenCopied(); // như lúc phát vé: mã mới và việc mã cũ chết phải có ở cả hai vùng
            UUID id = Ids.uuidV7();
            repo.insertReplacement(id, to, signer.sign(new TicketSigner.Content(id, old.performanceId(), old.priceZoneId(), old.seatId())), ticketId);
            if (gift) {
                long payer = old.giftFrom() == null ? from : old.giftFrom();
                repo.markGift(id, old.paidAs(), payer == to ? null : payer);
            }
            return id;
        });
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean giveUp(UUID ticketId, long userId) {
        return repo.giveUp(ticketId, userId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void revokeOrders(Collection<UUID> orderIds) {
        repo.revokeOrders(orderIds);
    }

    @Override
    public int revokeAll(long performanceId) {
        return repo.revokeAll(performanceId);
    }

    @Override
    public List<Long> holders(long performanceId) {
        return repo.holders(performanceId);
    }

    @Override
    public List<Long> revokedGiftHolders(long performanceId) {
        return repo.revokedGiftHolders(performanceId);
    }

    @Override
    public boolean enteredWithDeadCode(UUID ticketId) {
        return repo.hasIncident(ticketId);
    }
}
