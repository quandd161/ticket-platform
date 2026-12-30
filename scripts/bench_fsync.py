"""Que đo máy trong lúc benchmark: độ trễ fsync của ổ đĩa, và mỗi giây máy còn rảnh bao nhiêu nhân (idleCores; min = giây bận nhất). Fsync: 20 lần mỗi giây ghi nối 8 KB rồi fdatasync, tới khi bị kill (SIGTERM) thì in JSON.
Mọi COMMIT đều chờ fsync, nên p99 ở đây tăng thì mọi số đo của Postgres cùng xấu đi, dù lỗi không phải ở app. File tạm nằm ở /var/tmp, phải cùng ổ với dữ liệu Docker.
bench_fsync.py wait [giây]: đợi tới khi fsync p50 dưới 2 ms, tối đa chừng đó giây (mặc định 600). SSD của máy chính ghi vài GB là chậm đi hàng chục lần.
Chờ xong ổ vẫn có thể sụp lại giữa lượt đo, nên phải xem slowPct (% lần fsync quá 5 ms) của chính lượt đó."""
import json, os, signal, sys, tempfile, time

waits, idle = [], []
def idle_s():  # tổng giây rảnh của mọi nhân
    return sum(map(int, open("/proc/stat").readline().split()[4:6])) / os.sysconf("SC_CLK_TCK")
def stop(*_):
    waits.sort()
    print(json.dumps(dict(samples=len(waits), p50=round(waits[len(waits) // 2], 2), p99=round(waits[int(len(waits) * .99)], 1), max=round(waits[-1], 1), slowPct=round(100 * sum(w > 5 for w in waits) / len(waits), 1),
        idleCores=dict(avg=round(sum(idle) / len(idle), 1), min=round(min(idle), 1)) if idle else None) if waits else None))
    sys.stdout.flush(); os._exit(0)
if sys.argv[1:2] == ["wait"]:
    t0, limit = time.monotonic(), float(sys.argv[2]) if len(sys.argv) > 2 else 600
    with tempfile.TemporaryFile(dir="/var/tmp") as f:
        while True:
            w = []
            for _ in range(30): os.write(f.fileno(), b"x" * 8192); t = time.perf_counter(); os.fdatasync(f.fileno()); w.append((time.perf_counter() - t) * 1e3); time.sleep(.1)
            p50, waited = sorted(w)[15], time.monotonic() - t0
            if p50 < 2 or waited > limit: break
            time.sleep(5)
    if waited > 5: print(f"  ổ đĩa: đợi {waited:.0f}s, fsync p50 {p50:.1f} ms" + ("" if p50 < 2 else " (vẫn chậm, đo luôn)"))
    sys.exit()
signal.signal(signal.SIGTERM, stop)
with tempfile.TemporaryFile(dir="/var/tmp") as f:
    last, was = time.monotonic(), idle_s()
    while True:
        if (now := time.monotonic()) - last >= 1: idle.append(((i := idle_s()) - was) / (now - last)); last, was = now, i
        os.write(f.fileno(), b"x" * 8192); t = time.perf_counter(); os.fdatasync(f.fileno()); waits.append((time.perf_counter() - t) * 1e3); time.sleep(.05)
