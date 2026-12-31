package com.ticketing.remote.core;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.SalePhase;
import com.ticketing.identity.EndedSessions;
import com.ticketing.inventory.HoldExpiryGuard;

/** Những gì inventory và queue cần hỏi core. */
@RestController
class CoreEndpoints {

    private final CampaignApi campaign;
    private final List<HoldExpiryGuard> guards;
    private final EndedSessions sessions;

    CoreEndpoints(CampaignApi campaign, List<HoldExpiryGuard> guards, EndedSessions sessions) {
        this.campaign = campaign;
        this.guards = guards;
        this.sessions = sessions;
    }

    @GetMapping("/internal/performances/{performanceId}/sale-phases")
    List<SalePhase> phases(@PathVariable long performanceId) {
        return campaign.phases(performanceId);
    }

    @GetMapping("/internal/sale-phases/{salePhaseId}/access/{userId}")
    boolean hasAccess(@PathVariable long salePhaseId, @PathVariable long userId) {
        return campaign.hasAccess(salePhaseId, userId);
    }

    @GetMapping("/internal/ended-sessions")
    Map<Long, Integer> endedSessions(@RequestParam Instant since) {
        return sessions.endedSince(since);
    }

    @GetMapping("/internal/holds-to-keep")
    List<UUID> holdsToKeep(@RequestParam Instant now) {
        return guards.stream().map(g -> g.holdsToKeep(now)).flatMap(Collection::stream).toList();
    }
}
