"""N người xem trực tiếp (SSE) một suất diễn 10.000 ghế, trong lúc có người giữ ghế. Đo: từ lúc người giữ nhận 201 tới
lúc từng người xem nhận được thông báo. App phải đang chạy.

    ulimit -n 8192; python3 scripts/bench-viewers.py <cổng app> <số người xem> <số hold>
"""
import asyncio, json, statistics, sys, time, urllib.request
base, n, holds = "http://localhost:%s" % sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
port = int(sys.argv[1])
def post(path, body, **h):
    r = urllib.request.Request(base + path, json.dumps(body).encode(), {"Content-Type": "application/json", **h})
    return json.load(urllib.request.urlopen(r))
def get(p): return json.load(urllib.request.urlopen(base + p))
iso = lambda d: time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + d))
v = post("/api/admin/venues", dict(name="V", city="H", sections=[dict(code="S", name="S", kind="SEATED", rows=100, seatsPerRow=100)]))
e = post("/api/admin/events", dict(name="viewers", organizer="bench"))
p = post("/api/admin/performances", dict(eventId=e["id"], venueId=v["id"], startsAt=iso(9e5), priceZones=[dict(code="S", name="S", price=1, sectionCodes=["S"])]))["id"]
post(f"/api/admin/performances/{p}/sale-phases", dict(startsAt=iso(-60), endsAt=iso(9e4), perUserLimit=4))
zone = get(f"/api/performances/{p}/seat-map")["sections"][0]["priceZoneId"]
sent, lat, snap, dropped = {}, [], [0], [0]
async def viewer():
    r, w = await asyncio.open_connection("127.0.0.1", port, limit=2**22)
    w.write(f"GET /api/performances/{p}/availability/stream HTTP/1.1\r\nHost: x\r\n\r\n".encode())
    try:
        while line := await r.readline():
            if line.startswith(b"data:"):
                now = time.time(); m = json.loads(line[5:])
                if "taken" in m:
                    for s in m["taken"]:
                        if s in sent: lat.append(now - sent[s])
                else: snap[0] += 1
        dropped[0] += 1
    except asyncio.CancelledError: w.close()
async def main():
    t0 = time.time(); tasks = []
    for i in range(n):
        tasks.append(asyncio.create_task(viewer()))
        if i % 50 == 49: await asyncio.sleep(.02)
    while snap[0] < n and time.time() - t0 < 30: await asyncio.sleep(.1)
    print(f"{snap[0]}/{n} viewers connected in {time.time()-t0:.1f}s", flush=True)
    t1 = time.time()
    for i in range(holds):
        r = await asyncio.to_thread(post, f"/api/performances/{p}/holds", dict(bestAvailable=dict(priceZoneId=zone, quantity=2)), **{"X-User-Id": str(i+1), "Idempotency-Key": f"v{p}-{i}"})
        for it in r["items"]: sent[it["seatId"]] = time.time()
        await asyncio.sleep(.1)
    await asyncio.sleep(3)
    q = statistics.quantiles(lat, n=100)
    print(f"holds {holds} in {time.time()-t1-3:.0f}s, expected {2*holds*n} notices, got {len(lat)}, dropped connections {dropped[0]}")
    print(f"delay p50 {q[49]:.2f}s p95 {q[94]:.2f}s p99 {q[98]:.2f}s max {max(lat):.2f}s")
    for t in tasks: t.cancel()
asyncio.run(main())
