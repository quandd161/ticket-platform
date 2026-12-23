# ADR-0023: Giá động

- Trạng thái: Accepted — 2026-12-23
- Liên quan: [ADR-0010](0010-order-state-machine.md), [ADR-0016](0016-split-services.md), [ADR-0022](0022-resale.md)
- Dữ liệu: [giá động](../benchmarks/2026-12-23-dynamic-pricing.md)

## Bối cảnh

Ban tổ chức muốn giá theo nhu cầu: bán nhanh quá thì tăng, ế thì giảm. Phần thuật toán chỉ vài dòng. Phần khó là giá đổi trong lúc hàng nghìn người đang mua:
mỗi người phải biết mình trả bao nhiêu, hai server phải tính ra cùng một số, và sau này phải chứng minh được số đó đúng.

## Quyết định

### Người mua trả giá nào

1. **Giá được chốt lúc giữ vé**, không phải lúc checkout. Người đang điền thông tin không bị đổi giá. `orders.held_at` giữ lại giờ đó.
2. **Trả giá thấp nhất trong 60 giây trước lúc giữ vé.** Giá tăng lúc đang chọn vé thì vẫn được giá đã thấy; giá giảm thì được giá mới.
3. Tổng tiền hiện trên đơn trước khi trả. Trang mở quá 60 giây không làm mới thì vẫn có thể thấy khác, và người mua huỷ được.

### Giá của quá khứ không bao giờ đổi

4. **`price_change` chỉ ghi thêm, và giá mới có hiệu lực sau 2 giây.** Transaction đổi giá phải commit trước giờ hiệu lực ít nhất 1 giây, nếu không thì rollback.
   Một luật này cho ba điều:
   - Hỏi "giá lúc 10:00:05 là bao nhiêu" thì lúc nào cũng ra cùng một số, nên checkout gửi lại hay chạy song song không ra hai giá.
   - Cache 1 giây trong bộ nhớ của từng server luôn đúng: thay đổi nào chưa có trong cache thì cũng chưa tới giờ hiệu lực. Không cần báo các server xoá cache.
   - Kiểm tra lại được mọi đơn: invariant `priceMismatches` tính lại giá bằng một cách khác với code bán vé.
5. **Giá ra khỏi sơ đồ ghế** (được cache một ngày), sang `GET /api/performances/{id}/prices` (cache 1 giây).

### Thuật toán đổi giá

6. **So tốc độ vừa bán với tốc độ cần có từ giờ để hết vé đúng hạn** (`sellOutBy`). Nhanh hơn thì tăng, chậm hơn thì giảm, mỗi lần tối đa `maxStepPercent`, luôn nằm trong
   `[minPrice, maxPrice]`. Lệch dưới 10% thì đứng yên. Mỗi lần đổi ghi kèm lý do.
7. **Đếm vé trong đơn đã checkout, kể cả chưa trả tiền.** Đợi trả tiền thì tín hiệu trễ vài phút: lúc mở bán trông như không ai mua, và giá bị hạ oan.
8. **Chỉ quyết định khi đợt bán mở suốt cả chu kỳ.** Nhiều server cùng chạy job thì khoá dòng luật (`SKIP LOCKED`), mỗi chu kỳ chỉ một lần quyết định.
9. Ban tổ chức đặt giá tay được, trong khoảng của luật; lần sau thuật toán tính tiếp từ giá đó.

Giá nằm ở `catalog` cùng khu giá; module `pricing` chỉ ra quyết định. Cả hai ở service core.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Chốt giá lúc checkout | Giá tăng trong lúc người mua điền thông tin |
| Lưu giá vào hold | Inventory phải biết giá: thêm một thứ phải đồng bộ giữa hai service, trong khi biết giờ giữ vé là tính lại được |
| Client gửi giá đã thấy lên | Phải ký giá, và vẫn cần luật cho giá đã cũ |
| Có hiệu lực ngay, rồi báo các server xoá cache | Có khoảng hở mà hai server bán hai giá, và mất thông báo thì sai mãi |
| So tổng số vé đã bán với kế hoạch | Độ lệch cộng dồn từ trước làm giá tiếp tục tăng sau khi tốc độ đã đúng, rồi vọt quá xa. Trong mô phỏng thu ít hơn cách đã chọn khi vé nóng |
| Mô hình dự báo nhu cầu để tối đa doanh thu | Cần dữ liệu bán vé thật, dự án này không có |

## Hệ quả

- **Thuật toán nhắm tới hết vé đúng hạn, không nhắm tới nhiều tiền nhất.** Vé ế thì nó hạ giá, và có thể thu ít tiền hơn giữ nguyên giá. Muốn chặn thì đặt `minPrice` cao lên.
- **Chu kỳ đầu tiên giá thường bị hạ oan**: người mua mất khoảng một phút điền thông tin rồi mới checkout, nên lúc mới mở bán số đếm được gần bằng 0. Muốn hết hẳn thì phải đếm
  từ lúc giữ vé, tức là hỏi inventory; chưa làm.
- **Đợt bán hết vé trong vài giây thì giá động không kịp làm gì**, vì chu kỳ tính bằng chục giây. Với đợt đó thì đặt giá mở bán đúng, hoặc bốc thăm.
- Người ta có thể checkout rồi bỏ để kéo giá lên, hoặc chờ để giá xuống. Giới hạn vé mỗi người và `[min, max]` chặn được mức ảnh hưởng, không chặn được hành vi.
- Khu ít vé thì số đếm nhiễu. Nên chọn chu kỳ sao cho mỗi chu kỳ dự kiến bán từ khoảng 20 vé.
- Đồng hồ các server lệch nhau quá khoảng 1 giây thì các bảo đảm ở mục 4 không còn. Bản tách service lấy giờ giữ vé từ inventory và giờ hiệu lực từ core.
- Trần giá bán lại (ADR-0022) là số tiền từng người đã trả, nên hai vé cạnh nhau có thể có trần khác nhau.
- Dashboard hiện giá gốc của khu; doanh thu cộng từ đơn nên vẫn đúng.
- Khi nâng cấp bản tách service, cập nhật inventory trước core: core mới cần giờ giữ vé mà inventory cũ chưa gửi.
- Đơn từ trước V16 không có `held_at` và không được kiểm tra giá.

## Kiểm chứng

- `PricingRuleTests`, `PricingFlowTests` (cả v2b và v3), và một test đi qua hai service trong `SplitFlowTests`.
- `scripts/bench-pricing.sh`.
