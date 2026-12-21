import http from 'k6/http';

const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' } };

function post(baseUrl, path, body) {
  const res = http.post(`${baseUrl}${path}`, JSON.stringify(body), JSON_HEADERS);
  if (res.status !== 201) {
    throw new Error(`POST ${path} → ${res.status}: ${res.body}`);
  }
  return res.json();
}

/** Tạo venue + event + suất diễn có một khu vé đứng (GA) với `capacity` vé. */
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
  return { performanceId: perf.id, gaInventoryId: perf.gaInventories[0].gaInventoryId };
}

export function getInvariants(baseUrl, performanceId) {
  return http.get(`${baseUrl}/api/admin/invariants/${performanceId}`).json();
}
