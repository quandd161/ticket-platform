package com.ticketing.campaign;

import java.util.Optional;

/** Tìm đợt bán theo id. Tách khỏi {@link CampaignApi} vì inventory cũng hiện thực interface đó khi tách service mà không cần việc này. */
public interface SalePhaseLookup {

    record PhaseOf(long performanceId, SalePhase phase) {
    }

    /** Trong transaction của bên gọi: tới khi nó xong thì không ai dời hay xoá được đợt này. */
    Optional<PhaseOf> phase(long salePhaseId);
}
