#!/usr/bin/env bash
# Cảnh báo Redis đến trước lúc đầy bao lâu (infra/prometheus/alerts.yml)? Dùng đúng redis, redis-exporter, prometheus của compose.yaml nhưng ở project riêng,
# mỗi kịch bản một project, chạy song song, xoá khi xong (~4 phút: phải nạp với tốc độ bán thật).
#   full     nạp RATE hold/giây tới khi Redis từ chối
#   rescue   như trên; 20 giây sau cảnh báo đầu tiên thì làm theo hướng dẫn trong cảnh báo (nới RAM gấp đôi)
#   burst    nạp tới 60% rồi ngừng: báo nhầm bao lâu?
set -euo pipefail
cd "$(dirname "$0")/.."
SCENARIOS=${SCENARIOS:-"full rescue burst"} RATE=${RATE:-9400} REACT=${REACT:-20}
BATCH=${BATCH:-$(date +%Y%m%d-%H%M%S)-redis-alert}
export OUT_DIR="docs/benchmarks/raw/$BATCH"; mkdir -p "$OUT_DIR"
python3 scripts/bench_machine.py > "$OUT_DIR/machine.json"
trap 'for s in $SCENARIOS; do docker compose -p "ticketing-alert-$s" down -v >/dev/null 2>&1; done' EXIT

run() { # $1 = kịch bản, $2 = số thứ tự
  export REDIS_MEMORY=1536m REDIS_PORT=$((58600 + $2)) PROMETHEUS_PORT=$((58610 + $2))
  local project="ticketing-alert-$1" sha
  docker compose -p "$project" up -d redis redis-exporter prometheus >/dev/null 2>&1
  until [ "$(docker compose -p "$project" exec -T redis redis-cli ping 2>/dev/null | tr -d '\r')" = PONG ]; do sleep 0.5; done
  sha=$(docker compose -p "$project" exec -T redis redis-cli script load "$(cat scripts/redis-fill.lua)" | tr -d '\r')
  sleep 20   # để Prometheus có vài điểm đo lúc rỗng
  python3 - "$1" "$project" "$PROMETHEUS_PORT" "$sha" "$RATE" "$REACT" <<'PY'
import json, os, subprocess, sys, threading, time, urllib.request
name, project, port, sha, rate, react = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], int(sys.argv[5]), int(sys.argv[6])
redis = f"{project}-redis-1"
def cli(*a): return subprocess.run(["docker", "exec", redis, "redis-cli", *a], capture_output=True, text=True).stdout
def info():
    m = dict(l.split(":", 1) for l in cli("info", "memory").splitlines() if ":" in l)
    return (int(m["used_memory"]) - int(m["mem_not_counted_for_evict"])) / int(m["maxmemory"])
def firing():
    a = json.load(urllib.request.urlopen(f"http://localhost:{port}/api/v1/alerts"))["data"]["alerts"]
    return {x["labels"]["alertname"] for x in a if x["state"] == "firing" and x["labels"]["alertname"].startswith("Redis")}
t0, stop, r = time.time(), threading.Event(), {"scenario": name, "rate": rate, "firstSeenS": {}, "clearedS": {}, "fullS": None, "rescuedS": None, "refused": 0, "loadStoppedS": None}
now = lambda: round(time.time() - t0, 1)
def load():
    tick = time.time()
    while not stop.is_set(): # mỗi giây một lô RATE hold, chạy chồng nhau nếu lô trước chưa xong
        p = subprocess.Popen(["docker", "exec", redis, "redis-benchmark", "-q", "-n", str(rate), "-c", "10", "-P", "4", "-r", "1000000000", "evalsha", sha, "0", "__rand_int__"],
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        def check(p=p):
            if "OOM" in p.communicate()[0]:
                r["refused"] += 1
                if r["fullS"] is None: r["fullS"] = now()
        threading.Thread(target=check, daemon=True).start()
        tick += 1; time.sleep(max(0, tick - time.time()))
threading.Thread(target=load, daemon=True).start()
peak, series, first = 0, [], None
while now() < 260:
    used, on = info(), firing(); peak = max(peak, used); series.append([now(), round(used, 3), sorted(on)])
    for a in on: r["firstSeenS"].setdefault(a, now()); r["clearedS"].pop(a, None)
    for a in r["firstSeenS"]:
        if a not in on: r["clearedS"].setdefault(a, now())
    if first is None and on: first = now()
    if name == "burst" and used > 0.6 and r["loadStoppedS"] is None: stop.set(); r["loadStoppedS"] = now()
    if name == "rescue" and first and r["rescuedS"] is None and now() > first + react:
        subprocess.run(["docker", "update", "--memory", "3g", "--memory-swap", "3g", redis], check=True, capture_output=True); cli("config", "set", "maxmemory", "1536mb"); r["rescuedS"] = now()
    if name == "full" and r["fullS"] and now() > r["fullS"] + 15: break
    if name == "rescue" and r["rescuedS"] and now() > r["rescuedS"] + 70: break   # đã qua mức đầy cũ
    if name == "burst" and r["loadStoppedS"] and len(r["clearedS"]) == len(r["firstSeenS"]) and now() > r["loadStoppedS"] + 30: break
    time.sleep(0.5)
stop.set(); r["holds"] = int(cli("dbsize")) // 3; r["peakRatio"] = round(peak, 3); r["restarts"] = int(subprocess.run(["docker", "inspect", "-f", "{{.RestartCount}}", redis], capture_output=True, text=True).stdout)
r["series"] = series
json.dump(r, open(f"{os.environ['OUT_DIR']}/{name}.json", "w"))
print(json.dumps({k: v for k, v in r.items() if k != "series"}), flush=True)
PY
}
n=0; for s in $SCENARIOS; do n=$((n + 1)); run "$s" "$n" & done; wait
