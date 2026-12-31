"""Bảng so hai bản của scripts/bench-versions.sh. python3 scripts/bench_versions_summary.py docs/benchmarks/raw/<BATCH>
Mỗi ô là median các lượt [nhỏ nhất–lớn nhất]. Hai khoảng chồng lên nhau thì chưa nói được bản nào nhanh hơn."""
import glob, json, os, re, statistics, sys

out = sys.argv[1]
runs = {}
for f in sorted(glob.glob(f"{out}/*-*-*.json")):
    m = re.fullmatch(r"(old|new)-(\w+)-[\d.]+\.json", os.path.basename(f))
    if m: runs.setdefault(m[2], {}).setdefault(m[1], []).append(json.load(open(f)))
each = lambda r, who, n: 1000 * r["cpuMs"][who] / n   # CPU cho 1.000 việc: ít dao động hơn thời gian
ROWS = {
    "hold": [("vé giữ mỗi giây", lambda r: r["metrics"]["iterations"]["values"]["rate"]), ("p50 ms", lambda r: r["metrics"]["http_req_duration"]["values"]["med"]),
             ("p99 ms", lambda r: r["metrics"]["http_req_duration"]["values"]["p(99)"]), ("CPU app, ms/1.000", lambda r: each(r, "app", r["requests"])), ("CPU Postgres, ms/1.000", lambda r: each(r, "postgres", r["requests"]))],
    "seats": [("lượt mỗi giây", lambda r: r["iteration_rate"]), ("giữ được, p99 ms", lambda r: r["created_ms"]["p(99)"]), ("bị từ chối, p99 ms", lambda r: r["refused_ms"]["p(99)"]),
              ("CPU app, ms/1.000", lambda r: each(r, "app", r["iterations"]))],
    "pay": [("checkout p50 ms", lambda r: r["checkoutMs"]["med"]), ("checkout p99 ms", lambda r: r["checkoutMs"]["p(99)"]), ("mở giao dịch p50 ms", lambda r: r["startPaymentMs"]["med"]), ("k6 chạy, giây", lambda r: r["durationS"])],
    "gate": [("phát vé mỗi giây", lambda r: 1000 * r["tickets"] / r["issueMs"]), ("quét p50 ms", lambda r: r["scanMs"]["med"]), ("quét p99 ms", lambda r: r["scanMs"]["p(99)"]),
             ("CPU app, ms/1.000", lambda r: 1000 * r["scanCpuMs"]["app"] / r["tickets"]), ("CPU Postgres, ms/1.000", lambda r: 1000 * r["scanCpuMs"]["postgres"] / r["tickets"])],
    "arrive": [("vào hàng", lambda r: r["joined"]), ("p50 ms", lambda r: r["join_ms"]["med"]), ("p99 ms", lambda r: r["join_ms"]["p(99)"]), ("CPU app, ms/1.000", lambda r: each(r, "app", r["joined"]))],
}


def wrong(step, r):
    """Lý do lượt này sai, hoặc None. Sai thì không phải chuyện nhanh chậm."""
    if step == "hold" and (r["errors"] or r["overloaded"] or r["oversold"] or r["holdsCreated"] != r["requests"]): return "giữ vé lỗi"
    if step == "seats" and r["failed"]: return f"{r['failed']} lỗi"
    if step == "pay" and (r["flowFailed"] or r["sqlViolations"] or r["db"]["unfinished"] or r["db"]["paid"] != r["gatewayPaid"]): return f"tiền không khớp: {r['db']}"
    if step == "gate" and (r["results"]["error"] or r["results"]["sync_error"] or r["report"]["checkedIn"] != r["tickets"] or r["report"]["incidents"] != r["expected"]["incidents"]
                           or r["results"]["ALREADY_USED"] != r["expected"]["rejectedOnline"]): return f"soát vé sai: {r['results']} {r['report']}"
    if step == "arrive" and (r["failed"] or r["dropped"]): return f"lỗi {r['failed']}, k6 bỏ {r['dropped']}"


show = lambda v: f"{v:,.0f}" if v >= 100 else f"{v:.1f}"
print(json.load(open(f"{out}/versions.json")))
print("| Bước | Số đo | Bản cũ | Bản mới | Chênh |\n|---|---|---:|---:|---:|")
for step, rows in ROWS.items():
    if len(runs.get(step, {})) < 2: continue
    for label, get in rows:
        v = {ver: [get(r) for r in runs[step][ver]] for ver in ("old", "new")}
        mid = {ver: statistics.median(x) for ver, x in v.items()}
        cell = lambda ver: f"{show(mid[ver])} [{show(min(v[ver]))}–{show(max(v[ver]))}]"
        apart = min(v["new"]) > max(v["old"]) or max(v["new"]) < min(v["old"])
        print(f"| {step} | {label} | {cell('old')} | {cell('new')} | {100 * (mid['new'] / mid['old'] - 1):+.0f}%{'' if apart else ' (chồng nhau)'} |")
for step, by in runs.items():
    for ver, rs in by.items():
        for i, r in enumerate(rs, 1):
            if (why := wrong(step, r)): print(f"SAI: {ver} {step} lượt {i}: {why}")
            if (h := r.get("host")) and h["slowPct"] > 5: print(f"ổ đĩa chậm: {ver} {step} lượt {i}, {h['slowPct']}% lần fsync quá 5 ms")
