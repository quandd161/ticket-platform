# 02 — API chính

> Trạng thái: **draft v1** (2026-12-21). REST/JSON, prefix `/api`. Lỗi theo RFC 9457
> (`application/problem+json`) với `type` ổn định để k6 phân loại.
> P1 chưa có Identity: user gửi `X-User-Id: <long>` (chỉ dev/load test). P4 thay bằng JWT.

## Quy ước chung

| Chủ đề | Quy ước |
|---|---|
| Idempotency | Mọi POST tạo tài nguyên bắt buộc header `Idempotency-Key` (UUID do client sinh). Lặp lại cùng key + cùng user → trả lại kết quả cũ (200/201), không tạo mới. |
| Thời gian | Server trả `serverTime` trong response liên quan đến mở bán/hold để client đếm ngược theo đồng hồ server. |
| Cache | Dữ liệu tĩnh (catalog, layout seat map) có `ETag` + `Cache-Control: public, max-age`. Dữ liệu động (availability) `max-age` ngắn (1–2 s) hoặc push real-time (P3). |
| Mã lỗi nghiệp vụ | `409 seat-unavailable`, `409 sold-out`, `422 limit-exceeded`, `403 sale-not-open`, `410 hold-expired`, `429 rate-limited` |

## 1. Catalog (đọc)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/events?status=PUBLISHED&page=` | Danh sách sự kiện |
| GET | `/api/events/{eventId}` | Chi tiết + danh sách suất diễn |
| GET | `/api/performances/{perfId}` | Chi tiết suất: venue, khu giá, đợt bán, `serverTime` |
| GET | `/api/performances/{perfId}/seat-map` | **Layout tĩnh**: section, ghế (id, row, number, x, y, priceZone). Cache lâu. |
| GET | `/api/performances/{perfId}/availability` | **Động**: số còn lại theo khu giá + danh sách ghế không còn trống (compact: mảng seatId hoặc bitmap base64). |

Tách layout tĩnh và availability động là quyết định quan trọng: layout nặng (50k ghế) nhưng
cache được mãi; availability nhỏ và đổi liên tục.

## 2. Catalog (admin, P1)

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/admin/venues` | Tạo venue + sections (+ sinh ghế theo hàng/số ghế) |
| POST | `/api/admin/events` | Tạo event |
| POST | `/api/admin/performances` | Tạo suất, khu giá, gán ghế/khu GA vào khu giá, **khởi tạo inventory** |
| POST | `/api/admin/performances/{perfId}/sale-phases` | Tạo đợt bán `{startsAt, endsAt, perUserLimit}` (`kind` mặc định `GENERAL`; loại khác → `501` tới P4). `409 sale-phase-overlap` nếu chồng giờ |

## 3. Hold (giữ vé)

```http
POST /api/performances/{perfId}/holds
Idempotency-Key: 6f1c...
X-User-Id: 42

{ "seatIds": [1001, 1002] }                         # vé có ghế
{ "gaInventoryId": 7, "quantity": 2 }               # vé đứng
{ "bestAvailable": { "priceZoneId": 3, "quantity": 4 } }   # P3
```

`201 Created`
```json
{ "holdId": "0194...", "status": "ACTIVE", "expiresAt": "2026-12-21T10:10:00Z",
  "serverTime": "2026-12-21T10:00:00Z", "items": [ ... ], "totalAmount": 3000000 }
```

Lỗi: `409 seat-unavailable` (kèm danh sách ghế đã mất), `409 sold-out`, `422 limit-exceeded`,
`403 sale-not-open` (cả khi suất chưa có đợt bán nào).

Hold ghế là **all-or-nothing**: giữ được tất cả ghế yêu cầu hoặc không giữ ghế nào.

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/holds/{holdId}` | Trạng thái hold, thời gian còn lại |
| DELETE | `/api/holds/{holdId}` | Huỷ hold, trả vé về kho. Idempotent (huỷ lần 2 → 204). Đã checkout → `409 hold-in-checkout`. |

## 4. Checkout & Order

```http
POST /api/holds/{holdId}/checkout
Idempotency-Key: ...
{ "voucherCode": null }
```
`201` → `{ "orderId", "holdId", "status": "RESERVED", "totalAmount", "currency", "expiresAt", "serverTime", "items" }`.
Phần `"payment": { "redirectUrl" }` thêm vào khi có module `payment`.

Checkout lại cùng hold → `200` với đơn cũ, kể cả khi Idempotency-Key khác. Key đã dùng cho hold khác →
`409 idempotency-key-reused`. Có `voucherCode` → `501` tới P6.

`expiresAt` của đơn **không vượt** `expiresAt` của hold (không kéo dài thời gian giữ vé
bằng cách tạo đơn). `410 hold-expired` nếu hold đã hết hạn.

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/orders/{orderId}` | Trạng thái đơn (client poll sau khi thanh toán) |
| POST | `/api/orders/{orderId}/cancel` | Huỷ đơn chưa thanh toán, trả vé. Idempotent. `409 payment-in-progress` khi đang trả tiền |

## 5. Payment

**Mock gateway** (module `payment.mockgateway`, giả lập VNPay/MoMo, cấu hình được):

| Method | Path | Mô tả |
|---|---|---|
| POST | `/mock-gateway/payments` | Tạo giao dịch → `providerTxnId`, `redirectUrl` |
| POST | `/mock-gateway/pay/{providerTxnId}?outcome=SUCCESS\|FAIL` | "User bấm trả tiền"; gateway gửi webhook |
| PUT | `/mock-gateway/config` | `latencyMs`, `failureRate`, `duplicateWebhookRate`, `webhookDelayMs`, `dropWebhookRate` |
| GET | `/mock-gateway/payments/{providerTxnId}` | Tra cứu trạng thái (dùng cho đối soát khi webhook mất) |

**Webhook nhận kết quả:**

```http
POST /api/payments/webhooks/mock
X-Signature: hmac-sha256=...
{ "eventId": "evt_123", "providerTxnId": "txn_9", "orderId": "...", "amount": 3000000, "status": "SUCCEEDED" }
```

Xử lý: verify chữ ký → `INSERT payment_webhook_event ON CONFLICT DO NOTHING` (trùng → 200 ngay)
→ CAS trạng thái đơn → luôn trả `200` cho event hợp lệ (kể cả trùng) để gateway ngừng retry.
Kiểm tra `amount` khớp đơn.

## 6. Vận hành / dev

| Method | Path | Mô tả |
|---|---|---|
| GET | `/actuator/prometheus` | Metrics |
| GET | `/actuator/health` | Health |
| GET | `/api/admin/invariants/{perfId}` | Chạy các câu kiểm tra invariant, trả JSON (giống `scripts/check-invariants.sql`) |
