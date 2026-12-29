"""N người xem trực tiếp một suất diễn qua SSE. Đứt thì chờ ngẫu nhiên tới 3 giây rồi nối lại, như trình duyệt. Chạy tới khi bị dừng (SIGTERM).

    python3 scripts/sse_viewers.py <cổng gateway> <suất diễn> <số người> <file kết quả>
"""
import asyncio, json, random, signal, sys, time
port, perf, n, out = int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), sys.argv[4]
broken, refused, gaps, silent, slow = [], [], [], [0.0], []
async def viewer():
    lost, tried = None, []
    await asyncio.sleep(random.random() * 3)
    while True:
        got, t0, first = False, time.time(), ""
        try:
            r, w = await asyncio.open_connection("127.0.0.1", port, limit=2**22)
            w.write(f"GET /api/performances/{perf}/availability/stream HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".encode())
            last = time.time()
            while line := await r.readline():
                now = time.time()
                if got: silent[0] = max(silent[0], now - last)
                last = now
                first = first or line.decode().strip()
                if line.startswith(b"data:") and not got:
                    got = True
                    if lost:
                        gaps.append(now - lost); slow.append((round(now - lost, 1), int(lost), tried)); lost, tried = None, []
            w.close()
        except OSError:
            pass
        (broken if got else refused).append(int(time.time()))
        lost = lost or time.time()
        if not got: tried.append((round(time.time() - t0, 1), first))   # lần nối không ra dữ liệu: chờ bao lâu, dòng đầu nhận được
        await asyncio.sleep(random.random() * 3)
async def main():
    stop = asyncio.Event(); asyncio.get_running_loop().add_signal_handler(signal.SIGTERM, stop.set)
    tasks = [asyncio.create_task(viewer()) for _ in range(n)]
    await stop.wait()
    gaps.sort()
    json.dump(dict(viewers=n, broken=len(broken), refused=len(refused), backAfterS=dict(p50=gaps[len(gaps) // 2], max=gaps[-1]) if gaps else None,
                   longestSilenceS=round(silent[0], 1),
                   slowest=[dict(backAfterS=g, lostAt=a, tried=t) for g, a, t in sorted(slow, reverse=True)[:5]]), open(out, "w"))
    for t in tasks: t.cancel()
asyncio.run(main())
