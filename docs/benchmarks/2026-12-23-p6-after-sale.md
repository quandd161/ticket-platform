# P6 — sau khi bán: phát vé, giờ mở cổng, thông báo, voucher nóng

- Ngày đo: 2026-12-23, batch `raw/20261223-after-sale/` (máy: `machine.json`, Postgres 2 CPU, app 2 CPU / 1 GB)
- Chạy lại: `scripts/bench-after-sale.sh` (`PART=gate|notify|voucher`)
- Quyết định liên quan: [ADR-0017](../adr/0017-voucher.md), [ADR-0018](../adr/0018-qr-tickets-and-gate.md), [ADR-0019](../adr/0019-notifications.md)

## Tóm tắt

- **Giờ mở cổng (kịch bản 4): 40.000 vé, không vé nào được máy online cho vào hai lần.** 30 phút dồn thành 1 phút, một lượt quét p99 22 ms.
- **Máy offline để lọt 240 người dùng vé trùng**, đúng bằng con số tính trước. Server tìm ra đủ cả 240 sau khi đồng bộ, nhưng họ đã vào rồi.
- **Mức ưu tiên giữ cho thư báo vé đi ngay**: p50 72 ms khi có 10.000 thư nhắc đang chờ, so với 15 giây nếu xếp chung hàng.
- **Một mã voucher ai cũng dùng làm số đơn mỗi giây giảm khoảng 60%** (trung vị 1.709 → 691).

## 1. Phát vé và giờ mở cổng

10.000 đơn đã trả tiền, mỗi đơn 4 vé. 40 máy quét, 4 máy (10%) offline suốt buổi rồi mới đồng bộ. 2% số vé (800) có thêm một người cầm bản sao.

| | Kết quả |
|---|---|
| Phát 40.000 vé | 28,9 giây (~1.400 vé/giây) |
| Quét online | 36.720 lượt trong 60 giây; p50 4,0 / p99 22 / max 56 ms; 0 lỗi |
| Đồng bộ offline, lô tới 500 lượt | p50 520 / max 837 ms |
| CPU lúc soát vé | app 76,7 giây, Postgres 38,3 giây |

800 bản sao đi đâu:

| | Số bản sao | Tính trước |
|---|---|---|
| Máy online từ chối | 540 | 540 |
| Lọt qua vì ít nhất một máy offline, server ghi sự cố | 240 | 240 |
| Máy offline tự nhận ra vì đã quét vé đó | 20 | 20 |

Mỗi lô offline được gửi hai lần như khi mất câu trả lời: kết quả không đổi, sự cố không bị ghi hai lần. Kết thúc: 40.000 vé đã vào, invariant đúng.

**Chi phí chữ ký.** Ed25519 của JDK tốn khoảng 0,5 ms CPU cho mỗi lần ký hoặc kiểm tra (đo riêng, một luồng, ngoài container).
- Phát vé ký tuần tự trên một luồng, nên riêng phần ký đã là khoảng 20 trong 28,9 giây. Muốn nhanh hơn thì ký song song; chưa làm, vì khách chờ vé vài chục giây là
  chấp nhận được.
- Một lô 500 lượt mất khoảng 250 ms chỉ để kiểm tra chữ ký, gần nửa thời gian của lô.

## 2. Thông báo

10.000 thư nhắc đến hạn cùng lúc, tốc độ gửi 500 thư/giây. Trong khoảng 10 giây đầu có 100 thư báo vé chen vào.

| Thư báo vé | p50 | max |
|---|---|---|
| Có mức ưu tiên | 72 ms | 276 ms |
| Xếp chung một hàng | 15.046 ms | 19.510 ms |

Cả hai lần đều gửi đủ 10.100 thư, tốc độ ~510 thư/giây (giới hạn cộng phần dồn lúc đầu).

## 3. Voucher nóng

64 người ảo giữ một vé rồi checkout liên tục trong 10 giây, 3 vòng, đổi thứ tự giữa các vòng. Dùng v3 để kho vé không phải chỗ nghẽn.

| | Đơn/giây (3 vòng) | Checkout p50 | Checkout p99 | CPU Postgres mỗi đơn |
|---|---|---|---|---|
| Không voucher | 1.709 / 1.710 / 1.573 | 25–28 ms | 89–96 ms | 1,2 ms |
| Chung một mã, còn lượt | 666 / 1.032 / 691 | 48–82 ms | 205–298 ms | 1,9–2,9 ms |
| Mã đã hết | 0 (từ chối 2.500–3.400 lượt/giây) | 7–8 ms | 46–79 ms | 0,4–0,5 ms |

- Ở hai dòng đầu Postgres đã dùng hết 2 CPU, nên con số giảm 60% là của cấu hình này. Postgres có nhiều CPU hơn thì kết quả có thể khác; chưa đo.
- Mã đã hết thì bị loại bằng một câu đọc, trước khi đụng tới đơn.
- Invariant đúng ở cả 9 lượt đo, gồm cả số lượt đã dùng khớp với số đơn.

## Hạn chế và điều chưa rõ

- **Lần đo voucher đầu tiên bị bỏ** vì JVM chưa nóng: cùng cấu hình "không voucher" tăng dần 335 → 957 → 1.571 đơn/giây. Script giờ warm-up với 4 CPU và ghi
  `jitMs` ở mỗi lượt. Số cũ giữ ở `raw/20261223-after-sale-voucher-cold/`, không dùng để so sánh.
- Phần `gate` cũng chỉ warm-up 20 giây, nên độ trễ và CPU của nó có thể cao hơn khả năng thật. Chữ ký chiếm khoảng 22 trong 76,7 giây CPU của app; phần còn lại
  (~1,5 ms mỗi request) chưa tìm nguyên nhân.
- Chưa rõ vì sao vòng 2 của voucher nóng nhanh hơn hẳn hai vòng kia (1.032 so với ~680), và vì sao mỗi đơn dùng voucher tốn CPU Postgres gấp 2–2,5 lần.
- `gate` và `notify` chỉ đo một lần sau warm-up. Đơn đã trả tiền được ghi thẳng vào DB, không đi qua luồng mua.
- k6, app và Postgres chung một máy.
