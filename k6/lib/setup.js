import http from 'k6/http';

const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' } };

function post(baseUrl, path, body) {
  const res = http.post(`${baseUrl}${path}`, JSON.stringify(body), JSON_HEADERS);
  if (res.status !== 201) {
    throw new Error(`POST ${path} → ${res.status}: ${res.body}`);
  }
  return res.json();
}

/**
 * Tạo venue + event + suất diễn có một khu vé đứng (GA) với `capacity` vé, và một đợt bán đang mở.
 * SALE_PHASE=0: bỏ đợt bán, chỉ để đo bản app cũ chưa có module campaign.
 */
export function createGaPerformance(baseUrl, capacity, label) {
  const venue = post(baseUrl, '/api/admin/venues', {
    name: `Load Arena ${label}`, city: 'HCM',
    sections: [{ code: 'GA', name: 'Standing', kind: 'GA', capacity }],
  });
  const event = post(baseUrl, '/api/admin/events', { name: `Flash sale ${label}`, organizer: 'k6' });
  const perf = post(baseUrl, '/api/admin/performances', {
    eventId: event.id, venueId: venue.id,
    startsAt: new Date(Date.now() + 7 * 86400e3).toISOString(),
    priceZones: [{ code: 'GA', name: 'GA', price: 1500000, sectionCodes: ['GA'] }],
  });
  if (__ENV.SALE_PHASE !== '0') {
    post(baseUrl, `/api/admin/performances/${perf.id}/sale-phases`, {
      startsAt: new Date(Date.now() - 60e3).toISOString(),
      endsAt: new Date(Date.now() + 86400e3).toISOString(),
      perUserLimit: parseInt(__ENV.PER_USER_LIMIT || '4'),
    });
  }
  return { performanceId: perf.id, gaInventoryId: perf.gaInventories[0].gaInventoryId };
}

/** Suất diễn chỉ có một khu ghế `rows` × `perRow`, đang mở bán. `seatIds`: [hàng][ghế]. */
export function createSeatedPerformance(baseUrl, rows, perRow, label) {
  const venue = post(baseUrl, '/api/admin/venues', {
    name: `Seated ${label}`, city: 'HCM', sections: [{ code: 'VIP', name: 'VIP', kind: 'SEATED', rows, seatsPerRow: perRow }],
  });
  const event = post(baseUrl, '/api/admin/events', { name: `Seated sale ${label}`, organizer: 'k6' });
  const perf = post(baseUrl, '/api/admin/performances', {
    eventId: event.id, venueId: venue.id, startsAt: new Date(Date.now() + 7 * 86400e3).toISOString(),
    priceZones: [{ code: 'VIP', name: 'VIP', price: 4000000, sectionCodes: ['VIP'] }],
  });
  post(baseUrl, `/api/admin/performances/${perf.id}/sale-phases`, {
    startsAt: new Date(Date.now() - 60e3).toISOString(), endsAt: new Date(Date.now() + 86400e3).toISOString(), perUserLimit: 4,
  });
  const section = http.get(`${baseUrl}/api/performances/${perf.id}/seat-map`).json().sections[0];
  return { performanceId: perf.id, priceZoneId: section.priceZoneId, seatIds: section.rows.map((r) => r.seats.map((s) => s.id)) };
}

export function getInvariants(baseUrl, performanceId) {
  return http.get(`${baseUrl}/api/admin/invariants/${performanceId}`).json();
}
