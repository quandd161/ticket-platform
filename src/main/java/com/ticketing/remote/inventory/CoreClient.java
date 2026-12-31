package com.ticketing.remote.inventory;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.OpenPhases;
import com.ticketing.campaign.SalePhase;
import com.ticketing.inventory.HoldExpiryGuard;
import com.ticketing.remote.RemoteProperties;
import com.ticketing.remote.ServiceClient;

import io.micrometer.observation.ObservationRegistry;

import tools.jackson.databind.json.JsonMapper;

/** Inventory hỏi core. Đợt bán đi qua cache của {@link OpenPhases}, nên giữ vé không gọi core ở mỗi request. */
@Component
class CoreClient implements CampaignApi, OpenPhases.Source, HoldExpiryGuard {

    private final ServiceClient core;
    private final OpenPhases open = new OpenPhases(this);

    CoreClient(RemoteProperties props, JsonMapper json, ObservationRegistry observations) {
        this.core = new ServiceClient("core", props.coreUrl(), props, json, observations);
    }

    @Override
    public List<SalePhase> phases(long performanceId) {
        return core.get(new ParameterizedTypeReference<>() { }, "/internal/performances/{id}/sale-phases", performanceId);
    }

    @Override
    public boolean hasAccess(long salePhaseId, long userId) {
        return core.get(Boolean.class, "/internal/sale-phases/{id}/access/{user}", salePhaseId, userId);
    }

    @Override
    public SalePhase openPhase(long performanceId, long userId, Instant at) {
        return open.find(performanceId, userId, at);
    }

    /** {@code now} đi theo lời gọi, nên đồng hồ của core lệch cũng không sao. Core không trả lời → ném lỗi → sweeper dừng: thà trả vé về kho muộn còn hơn thu hồi vé của người đang trả tiền. */
    @Override
    public Collection<UUID> holdsToKeep(Instant now) {
        return core.get(new ParameterizedTypeReference<List<UUID>>() { }, "/internal/holds-to-keep?now={now}", now);
    }
}
