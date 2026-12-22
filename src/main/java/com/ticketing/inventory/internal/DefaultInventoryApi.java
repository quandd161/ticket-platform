package com.ticketing.inventory.internal;

import java.util.List;

import org.springframework.stereotype.Service;

import com.ticketing.inventory.GaAvailability;
import com.ticketing.inventory.InventoryApi;

@Service
class DefaultInventoryApi implements InventoryApi {

    private final InventoryRepository repo;
    private final InventoryProperties props;

    DefaultInventoryApi(InventoryRepository repo, InventoryProperties props) {
        this.repo = repo;
        this.props = props;
    }

    @Override
    public long initializeGa(long performanceId, long sectionId, long priceZoneId, int total) {
        return repo.insertGa(performanceId, sectionId, priceZoneId, total, props.bucketsForNewGa());
    }

    @Override
    public void initializeSeats(long performanceId, long priceZoneId, long[] seatIds) {
        if (seatIds.length > 0) {
            repo.insertSeats(performanceId, priceZoneId, seatIds);
        }
    }

    @Override
    public List<GaAvailability> gaAvailability(long performanceId) {
        return repo.gaAvailability(performanceId);
    }
}
