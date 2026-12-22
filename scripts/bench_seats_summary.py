"""Dùng bởi bench-seats.sh. add: gắn số liệu DB/CPU vào một file kết quả; table: in bảng median của cả batch."""
import collections
import glob
import json
import os
import statistics
import sys


def add(path, db, app_cpu_ms, pg_cpu_ms):
    r = json.load(open(path))
    r.update(db=json.loads(db), app_cpu_ms=int(app_cpu_ms), pg_cpu_ms=int(pg_cpu_ms))
    json.dump(r, open(path, "w"), indent=2)
    print(f"{os.path.basename(path)}: {r['iteration_rate']:.0f} req/s, created {r['created']}, refused {r['refused']}, "
          f"failed {r['failed']}", flush=True)


def table(folder):
    runs = collections.defaultdict(list)
    for path in sorted(glob.glob(folder + "/*.json")):
        r = json.load(open(path))
        if "iteration_rate" in r:
            runs[r["label"]].append(r)
    print("\n| Cấu hình | n | req/s (min–max) | giữ được: p50 / p99 ms | bị từ chối: p50 / p99 ms | ghế đã giữ | lỗi | câu SQL/req "
          "| CPU app / PG (s) |\n|---|---|---|---|---|---|---|---|---|")
    for label, rs in runs.items():
        med = lambda f: statistics.median(f(r) for r in rs)
        rate = [r["iteration_rate"] for r in rs]
        ms = lambda k: f"{med(lambda r: (r[k] or {}).get('med', 0)):.0f} / {med(lambda r: (r[k] or {}).get('p(99)', 0)):.0f}"
        seats = sorted({f"{r['created'] * r['qty']}/{r['seats'] * r['halls']}" for r in rs})
        print(f"| {label} | {len(rs)} | {statistics.median(rate):.0f} ({min(rate):.0f}–{max(rate):.0f}) | {ms('created_ms')} | "
              f"{ms('refused_ms')} | {', '.join(seats)} | {sum(r['failed'] for r in rs)} | "
              f"{med(lambda r: r['db']['calls'] / r['iterations']):.1f} | "
              f"{med(lambda r: r['app_cpu_ms']) / 1000:.1f} / {med(lambda r: r['pg_cpu_ms']) / 1000:.1f} |")


{"add": add, "table": table}[sys.argv[1]](*sys.argv[2:])
