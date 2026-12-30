"""In bảng markdown tổng hợp một batch benchmark: median theo chiến lược + từng lần chạy.
Lượt có hơn 5% lần fsync quá 5 ms (bình thường ~0%, xem docs/benchmarks/2026-12-30-slow-disk.md) được đánh dấu và không tính vào median: nó đo ổ đĩa, không đo code."""
import json
import pathlib
import statistics
import sys

batch = pathlib.Path(sys.argv[1])
rows = [json.load(open(f)) for f in sorted(batch.glob("*.json")) if f.name != "machine.json"]
host = lambda r: r.get("host") or {}  # batch cũ chưa ghi
slow_disk = lambda r: host(r)["slowPct"] > 5 if "slowPct" in host(r) else host(r).get("p50", 0) > 2
by = {}
for r in rows:
    by.setdefault(r["strategy"], []).append(r)

print(f"\n### Batch {batch.name}: tickets={rows[0]['tickets']} requests={rows[0]['requests']} vus={rows[0]['vus']}\n")
machine_file = batch / "machine.json"
if machine_file.exists():
    mc = json.load(open(machine_file))
    print(f"Máy: **{mc['label']}** — {mc['cpu_model']}, {mc['cpus']} CPU, {mc['mem_gb']} GB RAM, {mc['os']}, "
          f"Docker {mc['docker']}, commit `{mc['git_commit']}`{' (có thay đổi chưa commit)' if mc['git_dirty'] else ''}\n")
print("| Chiến lược | Lần | Hold tạo | Oversold | 409 hết vé | 503 | Lỗi khác | req/s | p50 ms | p95 ms | p99 ms | Hikari pending max | commit/s | checkpoint | fsync p50 ms, % lần chậm | Invariant |")
print("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
for s, runs in by.items():
    for i, r in enumerate(runs, 1):
        h, p = r["http"], r["prometheus"]
        print(f"| {s} | {i} | {r['holdsCreated']} | {r['oversold']} | {r['soldOut']} | {r['overloaded']} | {r['errors']} "
              f"| {h['rps']} | {h['p50_ms']:.0f} | {h['p95_ms']:.0f} | {h['p99_ms']:.0f} | {p['hikari_pending_max']} "
              f"| {p['pg_commits_per_s']} | {r['postgres_checkpoints_during_run']} | {host(r).get('p50', '-')}, {host(r).get('slowPct', '-')}{' (ổ chậm)' if slow_disk(r) else ''} | {'OK' if r['invariants']['ok'] else 'SAI'} |")

print("\n**Median theo chiến lược**\n")
print("| Chiến lược | Lượt tính | Oversold | req/s | p50 ms | p95 ms | p99 ms |")
print("|---|---|---|---|---|---|---|")
for s, every in by.items():
    runs = [r for r in every if not slow_disk(r)] or every  # lượt nào cũng chậm thì vẫn in, cột trên nói rõ
    med = lambda f: statistics.median(f(r) for r in runs)
    print(f"| {s} | {len(runs)}/{len(every)} | {max(r['oversold'] for r in every):.0f} | {med(lambda r: r['http']['rps']):.0f} | {med(lambda r: r['http']['p50_ms']):.0f} "
          f"| {med(lambda r: r['http']['p95_ms']):.0f} | {med(lambda r: r['http']['p99_ms']):.0f} |")
