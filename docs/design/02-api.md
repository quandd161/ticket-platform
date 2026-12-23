# 02 — API chính

> Trạng thái: **draft v1** (2026-12-21). REST/JSON, prefix `/api`. Lỗi theo RFC 9457
> (`application/problem+json`) với `type` ổn định để k6 phân loại.
> User gửi `Authorization: Bearer <token>`. Dev/load test gửi thẳng `X-User-Id: <long>` được khi `trust-user-header` bật (mặc định, ADR-0015).

## Quy ước chung

| Chủ đề | Quy ước |
|---|---|
| Idempotency | Mọi POST tạo tài nguyên bắt buộc header `Idempotency-Key` (UUID do client sinh). Lặp lại cùng key + cùng user → trả lại kết quả cũ (200/201), không tạo mới. |
| Thời gian | Server trả `serverTime` trong response liên quan đến mở bán/hold để client đếm ngược theo đồng hồ server. |
| Cache | Dữ liệu tĩnh (catalog, layout seat map) có `ETag` + `Cache-Control: public, max-age`. Dữ liệu động (availability) `max-age` 1 s hoặc đẩy real-time qua SSE. |
| Mã lỗi nghiệp vụ | `409 seat-unavailable`, `409 sold-out`, `422 limit-exceeded`, `403 sale-not-open`, `410 hold-expired`, `429 rate-limited` |
| Lỗi tạm thời | `503`: hệ thống quá tải hoặc một service không trả lời (`service-unavailable`). Gọi lại với **cùng** `Idempotency-Key`. |

## 1. Catalog (đọc)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/events?status=PUBLISHED&after=&limit=20` | Danh sách sự kiện, mới nhất trước → `{ "items": [{ "id", "name", "organizer", "status", "nextPerformanceAt" }], "nextCursor" }`. Phân trang bằng con trỏ: truyền `nextCursor` vào `after`. `status`: `PUBLISHED` hoặc `CANCELLED`; `limit` 1–100 |
| GET | `/api/events/{eventId}` | Chi tiết + danh sách suất diễn |
| GET | `/api/performances/{perfId}` | Chi tiết suất: venue, khu giá, đợt bán, `serverTime` |
| GET | `/api/performances/{perfId}/seat-map` | **Layout tĩnh** của các khu có ghế → `{ "priceZones", "sections": [{ "id", "code", "name", "priceZoneId", "rows": [{ "label", "y", "seats": [{ "id", "number", "x" }] }] }] }`. Có `ETag`, `max-age` 1 ngày, nén gzip |
| GET | `/api/performances/{perfId}/availability` | **Động** → `{ "serverTime", "asOf", "ga": [{ "gaInventoryId", "total", "available", ... }], "unavailableSeatIds": [...] }`. Trễ tối đa 1 giây (`asOf` là lúc đọc DB) |
| GET | `/api/performances/{perfId}/availability/stream` | Server-Sent Events cho người đang xem, xem dưới. `503 too-many-viewers` → chuyển sang gọi `/availability` định kỳ |

Stream gửi một `snapshot` khi vừa nối, rồi `change` khi có gì đổi (tối đa một lần mỗi giây):
```
event:snapshot
data:{"version":1,"ga":[...],"unavailableSeatIds":[1001,1002]}

event:change
data:{"version":2,"taken":[1003],"freed":[1001],"ga":null}
```
`ga` là null khi vé đứng không đổi. Nối lại (trình duyệt tự làm) thì nhận `snapshot` mới, client thay toàn bộ trạng thái cũ.

Tách layout tĩnh và availability động là quyết định quan trọng: layout nặng (50k ghế) nhưng
cache được mãi; availability nhỏ và đổi liên tục.

## 2. Catalog (admin, P1)

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/admin/venues` | Tạo venue + sections (+ sinh ghế theo hàng/số ghế) |
| POST | `/api/admin/events` | Tạo event |
| POST | `/api/admin/performances` | Tạo suất, khu giá, gán ghế/khu GA vào khu giá, **khởi tạo inventory** |
| POST | `/api/admin/performances/{perfId}/sale-phases` | Tạo đợt bán `{kind, startsAt, endsAt, perUserLimit}`. `kind`: `GENERAL` (mặc định), `PRESALE` (thêm `accessCode`), `VERIFIED_FAN` (thêm `registrationEndsAt`, `winnerCount`). `409 sale-phase-overlap` nếu chồng giờ với đợt khác |
| PUT, DELETE | `/api/admin/performances/{perfId}/waiting-room` | Bật/sửa phòng chờ `{opensAt, admitPerSecond, maxActive, passTtlSeconds}`, hoặc bỏ nó. `opensAt` nên trùng giờ mở đợt bán |

## 2b. Tài khoản, quyền mua, phòng chờ (P4)

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/auth/register`, `/api/auth/login` | `{email, password}` → `{ "userId", "accessToken", "expiresAt" }`. `409 email-taken`, `401 unauthenticated` |
| POST | `/api/sale-phases/{id}/access` | Presale: nhập mã `{accessCode}` một lần → `204`. `403 invalid-access-code` |
| POST, GET | `/api/sale-phases/{id}/registration` | Verified Fan: đăng ký (cần `X-Device-Id`) / xem kết quả → `{ "status": "PENDING" \| "WON" \| "LOST" }`. `409 registration-closed` |
| GET | `/api/sale-phases/{id}/lottery` | Công khai: `seedHash` (từ đầu), `seed` (sau khi bốc thăm), số người đăng ký |
| POST, GET | `/api/performances/{perfId}/queue` | Vào phòng chờ / xem chỗ của mình → `{ "state": "WAITING_FOR_OPEN" \| "WAITING" \| "ADMITTED", "ticket", "ahead", "etaSeconds", "pass", "passExpiresAt", "pollAfterMs" }` |
| GET | `/api/performances/{perfId}/queue/progress` | Công khai, cache 1 giây: `{ "admitted" }`. Tới lượt khi `admitted >= ticket`, lúc đó gọi lại `/queue` để lấy `pass` |

## 3. Hold (giữ vé)

```http
POST /api/performances/{perfId}/holds
Idempotency-Key: 6f1c...
X-User-Id: 42

{ "seatIds": [1001, 1002] }                         # vé có ghế
{ "gaInventoryId": 7, "quantity": 2 }               # vé đứng
{ "bestAvailable": { "priceZoneId": 3, "quantity": 4 } }   # hệ thống chọn ghế liền nhau
```

`201 Created`
```json
{ "holdId": "0194...", "status": "ACTIVE", "expiresAt": "2026-12-21T10:10:00Z",
  "serverTime": "2026-12-21T10:00:00Z", "items": [ ... ] }
```

Body có đúng một trong ba dạng trên. Tối đa 20 ghế mỗi hold, và giới hạn mỗi user tính chung ghế với vé đứng.

Suất có phòng chờ thì phải gửi kèm `X-Queue-Pass`, nếu không `403 queue-required`. Đợt presale/Verified Fan: `403 sale-access-required`.

Lỗi: `409 seat-unavailable` (kèm `seatIds`: các ghế đã mất), `409 sold-out`, `409 no-adjacent-seats` (`bestAvailable`: còn ghế
nhưng không đủ ghế liền nhau), `422 limit-exceeded`, `403 sale-not-open` (cả khi suất chưa có đợt bán nào).
Gọi lại được với cùng key: `503 quota-not-settled` (v3), `409 request-in-progress` (v3).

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
Mở thanh toán là lời gọi riêng, xem §5.

Trạng thái `CONFIRMING` (P5): tiền đã về, đang chờ inventory xác nhận vé; client poll tiếp.

Checkout lại cùng hold → `200` với đơn cũ, kể cả khi Idempotency-Key khác. Key đã dùng cho hold khác →
`409 idempotency-key-reused`. Có `voucherCode` → `501` tới P6.

`expiresAt` của đơn **không vượt** `expiresAt` của hold (không kéo dài thời gian giữ vé
bằng cách tạo đơn). `410 hold-expired` nếu hold đã hết hạn.

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/orders/{orderId}` | Trạng thái đơn (client poll sau khi thanh toán) |
| POST | `/api/orders/{orderId}/cancel` | Huỷ đơn chưa thanh toán, trả vé. Idempotent. `409 payment-in-progress` khi đang trả tiền |

## 5. Payment

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/orders/{orderId}/payments` | Mở giao dịch (hoặc lấy lại giao dịch đang mở) → `{ "paymentId", "orderId", "status", "amount", "currency", "redirectUrl" }`. Không cần `Idempotency-Key`. `410 order-expired`, `409 order-not-payable`, `503 gateway-unavailable` (gọi lại được) |

**Mock gateway** (package `payment.mockgateway`, giả lập VNPay/MoMo, cấu hình được):

| Method | Path | Mô tả |
|---|---|---|
| POST | `/mock-gateway/payments` | Tạo giao dịch theo `merchantRef` (idempotent) → `providerTxnId`, `redirectUrl` |
| POST | `/mock-gateway/pay/{providerTxnId}?outcome=SUCCESS\|FAIL` | "User bấm trả tiền"; gateway gửi webhook |
| GET | `/mock-gateway/payments?merchantRef=` | Tra cứu trạng thái (đối soát) |
| POST | `/mock-gateway/refunds?merchantRef=` | Hoàn tiền (idempotent) |
| GET, PUT | `/mock-gateway/config` | `latencyMs`, `failureRate`, `duplicateWebhookRate`, `webhookDelayMs`, `dropWebhookRate` |

**Webhook nhận kết quả:**

```http
POST /api/payments/webhooks/mock
X-Signature: hmac-sha256=...
{ "eventId": "evt_123", "providerTxnId": "txn_9", "merchantRef": "<paymentId>", "amount": 3000000, "status": "SUCCEEDED" }
```

Xử lý (một transaction): verify chữ ký (`401` nếu sai) → `INSERT payment_webhook_event ON CONFLICT DO NOTHING` (trùng → `200`
ngay) → áp kết quả vào payment và đơn → `200`. Lỗi tạm thời → `503`, không lưu event, để gateway gửi lại. Sai `amount`, đơn đã
đóng hoặc đã được trả bằng giao dịch khác → `200` và hoàn tiền (ADR-0011).

## 6. Vận hành / dev

| Method | Path | Mô tả |
|---|---|---|
| GET | `/actuator/prometheus` | Metrics |
| GET | `/actuator/health` | Health |
| GET | `/api/admin/invariants/{perfId}` | Chạy các câu kiểm tra invariant, trả JSON (giống `scripts/check-invariants.sql`) |
