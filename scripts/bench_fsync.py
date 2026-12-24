"""Que đo độ trễ fsync của ổ đĩa trong lúc benchmark: 20 lần mỗi giây ghi nối 8 KB rồi fdatasync, tới khi bị kill (SIGTERM) thì in JSON.
Mọi COMMIT đều chờ fsync, nên p99 ở đây tăng thì mọi số đo của Postgres cùng xấu đi, dù lỗi không phải ở app. File tạm nằm ở /var/tmp, phải cùng ổ với dữ liệu Docker."""
import json, os, signal, sys, tempfile, time

waits = []
def stop(*_):
    waits.sort()
    print(json.dumps(dict(samples=len(waits), p50=round(waits[len(waits) // 2], 2), p99=round(waits[int(len(waits) * .99)], 1), max=round(waits[-1], 1)) if waits else None))
    sys.stdout.flush(); os._exit(0)
signal.signal(signal.SIGTERM, stop)
with tempfile.TemporaryFile(dir="/var/tmp") as f:
    while True:
        os.write(f.fileno(), b"x" * 8192); t = time.perf_counter(); os.fdatasync(f.fileno()); waits.append((time.perf_counter() - t) * 1e3); time.sleep(.05)
