"""Mô phỏng hai cách điều khiển giá trên cùng một mô hình cầu GIẢ ĐỊNH (ADR-0023), dùng để chọn thuật toán. Không cần app.

Người mua đến ngẫu nhiên, mức giá chấp nhận phân bố đều 0,3–3 triệu, trả giá thấp nhất của hai chu kỳ gần nhất. 2.000 vé, 30 phút, chu kỳ 60 giây, giá gốc 1,5 triệu,
khoảng 0,75–3 triệu: giống `scripts/bench-pricing.sh PART=market`.

  fixed  giá đứng yên
  gap    so tổng số vé đã bán với kế hoạch bán đều
  pace   so tốc độ vừa bán với tốc độ cần có từ giờ (cách app dùng)
"""
import random
from statistics import mean

CAPACITY, SECONDS, INTERVAL, STEP, BASE, LOW, HIGH = 2000, 1800, 60, 0.10, 1.5e6, 0.75e6, 3e6


def run(signal, arrivals, lag, seed):
    """lag: số chu kỳ từ lúc giữ vé tới lúc thuật toán đếm được vé đó"""
    r = random.Random(seed)
    price = previous = BASE
    sold = revenue = seen = last_seen = 0
    bought, prices, sold_out = [], [BASE], None
    for i in range(1, SECONDS // INTERVAL + 1):
        visitors = max(0, round(r.gauss(arrivals * INTERVAL, (arrivals * INTERVAL) ** 0.5)))
        accept = min(1, max(0, (3e6 - price) / 2.7e6))
        n = min(CAPACITY - sold, sum(r.random() < accept for _ in range(visitors)))
        sold += n
        revenue += n * min(price, previous)
        bought.append(n)
        if sold == CAPACITY and sold_out is None:
            sold_out = i * INTERVAL
        seen += bought[-1 - lag] if len(bought) > lag else 0
        left = SECONDS - i * INTERVAL
        previous = price
        if left > 0 and seen < CAPACITY and signal != "fixed":
            if signal == "pace":
                off = (seen - last_seen) / INTERVAL / ((CAPACITY - seen) / left) - 1
            else:
                off = (seen / CAPACITY - i * INTERVAL / SECONDS) * 10  # lệch 10 điểm phần trăm là hết cỡ
            if abs(off) >= 0.1:
                price = min(HIGH, max(LOW, price * (1 + STEP * max(-1, min(1, off)))))
        last_seen = seen
        prices.append(price)
    return sold, revenue / 1e9, min(prices) / 1e6, max(prices) / 1e6, sold_out or SECONDS


print("cầu (người/giây)  trễ     cách    bán   doanh thu  giá thấp nhất–cao nhất  hết vé lúc (trung bình 40 lần)")
for arrivals in (4, 2, 0.8):
    for lag in (0, 1, 4):
        for signal in ("fixed", "gap", "pace"):
            m = [mean(x) for x in zip(*(run(signal, arrivals, lag, s) for s in range(40)))]
            print(f"{arrivals:16}  {lag * INTERVAL:3}s  {signal:6} {m[0]:5.0f}  {m[1]:5.2f} tỉ   {m[2]:.2f}–{m[3]:.2f} triệu        {m[4]:5.0f}s")
