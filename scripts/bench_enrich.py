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


result_file, inv_file, pgss_file, checkpoints, t0, t1, db_file, drain_s, host_file = sys.argv[1:10]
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
# Mọi câu lệnh tới DB từ lúc bắt đầu tới khi DB bắt kịp; ledger_drain_s = DB trễ bao lâu sau request cuối (v3).
r["db"] = json.load(open(db_file))
r["db"]["calls_per_request"] = round(r["db"]["calls"] / r["requests"], 2)
r["db"]["exec_ms_per_request"] = round(r["db"]["exec_ms"] / r["requests"], 3)
r["ledger_drain_s"] = float(drain_s)
r["postgres_checkpoints_during_run"] = int(checkpoints)
r["host"] = json.load(open(host_file))  # fsync của ổ đĩa (ms) và số nhân máy còn rảnh trong lúc chạy: lượt chậm thì xem ở đây trước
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
      f"invariants_ok={inv.get('ok')} drain={drain_s}s db_calls/req={r['db']['calls_per_request']} checkpoints={checkpoints} host={r['host']}")
