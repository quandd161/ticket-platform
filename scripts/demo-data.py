#!/usr/bin/env python3
"""Tạo dữ liệu để xem thử trang mua vé: scripts/demo-data.py [http://localhost:8080]
App phải đang tin X-User-Id (TRUST_USER_HEADER=true, mặc định khi dev), vì script gọi API admin."""
import json, sys, urllib.error, urllib.request
from datetime import datetime, timedelta, timezone

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080").rstrip("/")
NOW = datetime.now(timezone.utc)


def call(method, path, body):
    req = urllib.request.Request(BASE + "/api/admin" + path, json.dumps(body).encode(), {"Content-Type": "application/json", "X-User-Id": "1"}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return json.loads(r.read() or "null")
    except urllib.error.HTTPError as e:
        sys.exit(f"{method} {path}: {e.code} {e.read().decode()}")
    except urllib.error.URLError as e:
        sys.exit(f"Không gọi được {BASE}: {e.reason}. App đã chạy chưa?")


def at(**delta):
    return (NOW + timedelta(**delta)).isoformat().replace("+00:00", "Z")


def evening(days):
    return (NOW + timedelta(days=days)).replace(hour=12, minute=30, second=0, microsecond=0).isoformat().replace("+00:00", "Z")


theatre = call("POST", "/venues", {"name": "Nhà hát Bến Thuyền", "city": "TP.HCM", "sections": [
    {"code": "A", "name": "Khu A", "kind": "SEATED", "rows": 8, "seatsPerRow": 16},
    {"code": "B", "name": "Khu B", "kind": "SEATED", "rows": 10, "seatsPerRow": 20},
    {"code": "GA", "name": "Sân đứng", "kind": "GA", "capacity": 300}]})["id"]


def show(event, days, phases, prices=(1_500_000, 900_000, 450_000)):
    perf = call("POST", "/performances", {"eventId": event, "venueId": theatre, "startsAt": evening(days), "priceZones": [
        {"code": c, "name": n, "price": p, "sectionCodes": [c]} for c, n, p in zip(("A", "B", "GA"), ("Hạng nhất", "Hạng nhì", "Sân đứng"), prices)]})["id"]
    for phase in phases:
        call("POST", f"/performances/{perf}/sale-phases", phase)
    return perf


def event(name, organizer, description):
    return call("POST", "/events", {"name": name, "organizer": organizer, "description": description})["id"]


general = {"startsAt": at(minutes=-1), "endsAt": at(days=9), "perUserLimit": 4}
rain = event("Mưa trên phố cũ", "Nhóm nhạc Hiên Nhà", "Hai giờ nhạc mộc với dàn dây nhỏ.")
first = show(rain, 10, [general])
call("PUT", f"/performances/{first}/refund-window", {"closesAt": at(days=5), "feePercent": 10})
show(rain, 11, [{"kind": "PRESALE", "startsAt": at(minutes=-1), "endsAt": at(days=2), "perUserLimit": 2, "accessCode": "HIENNHA"}, {**general, "startsAt": at(days=2)}])

crowd = event("Đêm trống hội", "Xưởng Trống Làng", "Suất đông người, vào mua phải qua phòng chờ.")
busy = show(crowd, 20, [general])
call("PUT", f"/performances/{busy}/waiting-room", {"opensAt": at(minutes=-1), "admitPerSecond": 5, "maxActive": 100, "passTtlSeconds": 600})

soon = event("Kịch: Chuyến đò cuối", "Sân khấu Nhỏ", "Mở bán ngày mai.")
show(soon, 30, [{**general, "startsAt": at(days=1), "endsAt": at(days=29)}], (600_000, 400_000, 200_000))
print(f"Đã tạo 3 sự kiện, 4 suất diễn. Mã mời của suất thứ hai: HIENNHA. Mở {BASE}/")
