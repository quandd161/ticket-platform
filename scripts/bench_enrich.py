"""Gộp invariant, pg_stat_statements, checkpoint và metric Prometheus vào file kết quả k6, bỏ phần metrics thô."""
import json
import os
import sys
import urllib.parse
import urllib.request

PROM = f"http://localhost:{os.environ.get('PROMETHEUS_PORT', '59090')}/api/v1/query"


def prom(expr, at):
    url = PROM + "?" + urllib.parse.urlencode({"query": expr, "time": at})
    try:
        res = json.load(urllib.request.urlopen(url, timeout=5))["data"]["result"]
        return round(float(res[0]["value"][1]), 3) if res else None
    except Exception:
        return None


result_file, inv_file, pgss_file, checkpoints, t0, t1 = sys.argv[1:7]
t0, t1 = int(t0), int(t1)
r = json.load(open(result_file))
m = r.pop("metrics")
dur = m["http_req_duration"]["values"]
# Cửa sổ = đúng thời gian chạy; chạy < 15s thì số Prometheus (scrape 5s) không tin được.
window = f"{max(t1 - t0, 5)}s"
at = t1

r["http"] = {
    "rps": round(m["http_reqs"]["values"]["rate"], 1),
    "p50_ms": round(dur["med"], 1), "p95_ms": round(dur["p(95)"], 1),
    "p99_ms": round(dur["p(99)"], 1), "max_ms": round(dur["max"], 1),
    "duration_s": t1 - t0,
}
r["invariants"] = json.load(open(inv_file))
r["pg_stat_statements"] = json.load(open(pgss_file))
r["postgres_checkpoints_during_run"] = int(checkpoints)
r["prometheus"] = {
    "app_cpu_avg": prom(f'avg_over_time(process_cpu_usage{{job="ticketing-app"}}[{window}])', at),
    "hikari_pending_max": prom(f'max_over_time(hikaricp_connections_pending[{window}])', at),
    "hikari_acquire_avg_s": prom(f'increase(hikaricp_connections_acquire_seconds_sum[{window}]) / '
                                 f'increase(hikaricp_connections_acquire_seconds_count[{window}])', at),
    "pg_commits_per_s": prom(f'rate(pg_stat_database_xact_commit{{datname="ticketing"}}[{window}])', at),
    "pg_rollbacks_per_s": prom(f'rate(pg_stat_database_xact_rollback{{datname="ticketing"}}[{window}])', at),
    # v2c: bucket đã chọn vừa hết → chọn lại; lần phải khoá mọi bucket; deadlock phải chạy lại
    "retries_bucket_empty": prom(f'sum(increase(ticketing_hold_tx_retries_total{{reason="bucket-empty"}}[{window}]))', at),
    "retries_deadlock": prom(f'sum(increase(ticketing_hold_tx_retries_total{{reason="deadlock"}}[{window}]))', at),
    "bucket_lock_all": prom(f'sum(increase(ticketing_inventory_bucket_lock_all_total[{window}]))', at),
}
json.dump(r, open(result_file, "w"), indent=2, ensure_ascii=False)
inv = r["invariants"]
print(f"  run → rps={r['http']['rps']} p99={r['http']['p99_ms']}ms oversold={r['oversold']} "
      f"invariants_ok={inv.get('ok')} checkpoints={checkpoints}")
