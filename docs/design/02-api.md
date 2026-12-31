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
| Lỗi tạm thời | `503`: hệ thống quá tải hoặc một service không trả lời (`service-unavailable`), hoặc đang quá đông (`too-busy`, có `Retry-After`; chưa có gì được làm). Gọi lại với **cùng** `Idempotency-Key`. |

**Khi chạy nhiều vùng** (ADR-0024). Client gọi cửa vào gần mình; cửa vào nhìn ID trong URL và gửi tới đúng nơi.

| Chủ đề | Quy ước |
|---|---|
| URL không có ID | `POST /api/auth/*`, `GET /api/events`, API admin tạo mới: thêm `?cell=<số cụm>`. Không có thì là cụm của vùng đang gọi. Đăng nhập phải tới đúng cụm đã đăng ký; token dùng được ở mọi cụm |
| `503 other-region-unreachable` | Đang tạm ngừng nhận tiền vì chưa chép được đơn sang vùng kia. Hold và đơn vẫn còn, gọi lại sau |
| `503 read-only-region` | Đang chuyển vùng, chưa có gì được làm. Gọi lại với cùng `Idempotency-Key` |
| `503 region-unavailable` | Cửa vào không gọi được vùng đang giữ sự kiện này. **Không biết request đã được làm hay chưa**: gọi lại với cùng `Idempotency-Key` |
| Sau khi chuyển vùng | Hold hoặc đơn chưa trả tiền có thể biến mất (`404`): mua lại từ đầu |

## 1. Catalog (đọc)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/events?status=PUBLISHED&after=&limit=20` | Danh sách sự kiện, mới nhất trước → `{ "items": [{ "id", "name", "organizer", "status", "nextPerformanceAt" }], "nextCursor" }`. Phân trang bằng con trỏ: truyền `nextCursor` vào `after`. `status`: `PUBLISHED` hoặc `CANCELLED`; `limit` 1–100 |
| GET | `/api/events/{eventId}` | Chi tiết + danh sách suất diễn |
| GET | `/api/performances/{perfId}` | Chi tiết suất: venue, khu giá kèm giá lúc này, đợt bán, `serverTime` |
| GET | `/api/performances/{perfId}/seat-map` | **Layout tĩnh** của các khu có ghế → `{ "priceZones", "sections": [{ "id", "code", "name", "priceZoneId", "rows": [{ "label", "y", "seats": [{ "id", "number", "x" }] }] }] }`. Có `ETag`, `max-age` 1 ngày, nén gzip. `priceZones` chỉ có tên, không có giá |
| GET | `/api/performances/{perfId}/prices` | Giá lúc này → `{ "priceZones": [{ "id", "code", "name", "price", "basePrice", "currency" }], "serverTime" }`. `max-age` 1 giây. Người mua trả giá thấp nhất trong 60 giây trước lúc giữ vé (ADR-0023) |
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

**Ai gọi được `/api/admin/**`** (ADR-0031): `ADMIN` gọi được tất cả. `ORGANIZER` chỉ đụng được sự kiện, suất diễn, khu giá, vé của ban mình, của ban khác thì `403 not-your-event`.
Các API về tài khoản, ban tổ chức, đối chiếu sao kê và `resale/payouts` thì `ORGANIZER` nhận `403 admin-only`. Chế độ dev không kiểm tra.
`ADMIN` chưa bật đăng nhập hai lớp thì nhận `403 two-factor-not-set-up` ở mọi API này (ADR-0032).

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/admin/venues` | Tạo venue + sections (+ sinh ghế theo hàng/số ghế, tối đa 200.000 ghế mỗi khu) |
| GET | `/api/admin/venues` | 200 địa điểm mới nhất kèm các khu |
| POST | `/api/admin/events` | Tạo event. Admin gửi `organizerId` để giao cho một ban, hoặc `organizer` là tên tự gõ. Ban tổ chức tự tạo thì event thuộc về họ |
| GET | `/api/admin/events` | Các event mình quản lý, mới nhất trước |
| PUT | `/api/admin/events/{eventId}/organizer` | Chỉ admin. `{ "organizerId" }` giao event cho một ban, `null` là thu lại. Có tác dụng ngay |
| GET, POST | `/api/admin/organizers` | Chỉ admin. Các ban và người của từng ban; thêm ban `{ "name" }`. `409 organizer-exists` |
| GET | `/api/admin/organizers/{organizerId}/staff` | Người (`members`), máy quét (`scanners`) và lời mời đang chờ của một ban (ADR-0033) |
| DELETE | `/api/admin/organizers/{organizerId}/staff/{userId}` | Gỡ một người, hoặc tắt hẳn một máy quét → `204`. `409 own-account` |
| POST | `/api/admin/organizers/{organizerId}/invites` | Mời `{ "email", "role": "ORGANIZER" \| "GATE" }`, hết hạn sau 7 ngày; mời lại là gia hạn. `409 already-member` |
| DELETE | `/api/admin/organizers/{organizerId}/invites/{inviteId}` | Rút lời mời → `204` |
| POST | `/api/admin/organizers/{organizerId}/scanners` | Thêm máy quét `{ "name" }` → `{ "userId", "name", "login", "password" }`; `password` chỉ đọc được lần này |
| POST | `/api/admin/performances` | Tạo suất, khu giá, gán ghế/khu GA vào khu giá, **khởi tạo inventory** |
| POST | `/api/admin/performances/{perfId}/sale-phases` | Tạo đợt bán `{kind, startsAt, endsAt, perUserLimit}`. `kind`: `GENERAL` (mặc định), `PRESALE` (thêm `accessCode`), `VERIFIED_FAN` (thêm `registrationEndsAt`, `winnerCount`). `409 sale-phase-overlap` nếu chồng giờ với đợt khác |
| PUT | `/api/admin/performances/{perfId}/sale-phases/{id}` | Sửa đợt chưa mở, hoặc đổi giờ đóng của đợt đang mở. Cùng các trường trên trừ `kind`; `accessCode`, `registrationEndsAt`, `winnerCount` bỏ trống là giữ nguyên. `409 lottery-drawn`. Từ 10 giây trước giờ mở thì chỉ `endsAt` được khác, còn lại `409 sale-phase-started`; `endsAt` đã qua là đóng ngay; đợt đã đóng thì `409 sale-phase-ended` |
| DELETE | `/api/admin/performances/{perfId}/sale-phases/{id}` | Xoá đợt chưa mở → `204`, gọi lại cũng `204`. `409 sale-phase-started`, `409 sale-phase-registered` nếu đã có người đăng ký bốc thăm |
| PUT | `/api/admin/price-zones/{zoneId}/price` | Đặt giá `{ "price" }` → `{ "price", "effectiveAt" }`, có hiệu lực sau 2 giây; `effectiveAt` null nếu giá vốn đã vậy. `409 price-out-of-range` nếu ngoài khoảng của luật, `503 price-change-too-slow` thì gọi lại |
| PUT, DELETE | `/api/admin/price-zones/{zoneId}/pricing-rule` | Bật/sửa giá động `{minPrice, maxPrice, sellOutBy, maxStepPercent = 10, intervalSeconds = 60}`, hoặc bỏ nó (giá đứng yên ở mức hiện tại). Giá hiện tại phải nằm trong khoảng, nếu không `409 price-out-of-range` |
| GET | `/api/admin/performances/{perfId}/pricing` | Các luật và 1.000 lần đổi giá gần nhất, kèm lý do |
| PUT, GET, DELETE | `/api/admin/performances/{perfId}/waiting-room` | Bật/sửa phòng chờ `{opensAt, admitPerSecond, maxActive, passTtlSeconds}`, hoặc bỏ nó. `opensAt` nên trùng giờ mở đợt bán |

## 2b. Tài khoản, quyền mua, phòng chờ (P4)

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/auth/register`, `/api/auth/login` | `{email, password}` → `{ "userId", "accessToken", "expiresAt", "emailVerified", "role", "twoFactor" }`, thêm `organizerId`, `organizer` nếu thuộc một ban. Tài khoản bật hai lớp thì `login` cần thêm `code`: thiếu là `403 two-factor-code-required`, sai là `422 wrong-code`, mã vừa dùng rồi là `422 code-already-used`, sai 5 lần là `429 two-factor-blocked`. `403 account-locked`, `409 email-taken`, `401 unauthenticated` |
| POST | `/api/auth/email-code` | Gửi lại mã xác minh → `204`. `429 code-just-sent` |
| POST | `/api/auth/verify-email` | `{ "code" }` → phiên mới như khi đăng nhập; token cũ vẫn là "chưa xác minh". `422 wrong-code`, `410 code-expired` |
| POST | `/api/auth/forgot-password` | `{ "email" }` → luôn `204`, có tài khoản thì gửi mã |
| POST | `/api/auth/reset-password` | `{ "email", "code", "password" }` → phiên mới, email coi như đã xác minh. `422 wrong-code`. Tài khoản bật hai lớp thì mật khẩu **đã đổi** nhưng trả `403 two-factor-code-required`: đăng nhập lại kèm mã |
| GET | `/api/auth/invites` | Lời mời làm việc gửi tới email của mình: `{ "invites": [{ "id", "organizer", "role", "expiresAt" }] }` |
| POST, DELETE | `/api/auth/invites/{id}/accept`, `/api/auth/invites/{id}` | Nhận → phiên mới mang quyền mới; từ chối → `204`. `410 invite-gone`, `409 already-staff` |
| POST | `/api/auth/two-factor/setup` | `{ "password" }`, thêm `code` nếu đang bật → `{ "secret", "uri", "qr" }` (`qr` là SVG), dùng trong 10 phút. Chưa bật cho tới bước sau (ADR-0032) |
| POST | `/api/auth/two-factor/turn-on` | `{ "code" }` → `{ "recoveryCodes", "session" }`; mọi phiên cũ hết hiệu lực. `410 two-factor-setup-expired` |
| POST | `/api/auth/two-factor/turn-off` | `{ "code" }` → phiên mới. Admin thì `409 two-factor-mandatory` |
| POST | `/api/auth/change-password` | `{ "currentPassword", "newPassword" }` → phiên mới, mọi phiên cũ hết hiệu lực. `422 wrong-password` |
| POST | `/api/auth/logout-everywhere` | Mọi token đã cấp hết hiệu lực sau tối đa khoảng 2 giây → `204` |
| GET | `/api/admin/users?email=`, `/api/admin/users/{id}` | `{ "id", "email", "role", "emailVerified", "locked", "createdAt", "twoFactor", "organizerId", "organizer" }`, hai trường cuối chỉ có khi thuộc một ban |
| PUT | `/api/admin/users/{id}/role` | `{ "role": "USER" \| "ADMIN" \| "ORGANIZER" \| "GATE", "organizerId" }`. `ORGANIZER` phải có `organizerId`, `GATE` thì tuỳ. `409 own-account` |
| PUT, DELETE | `/api/admin/users/{id}/lock` | Khoá, mở khoá. `409 own-account` |
| DELETE | `/api/admin/users/{id}/two-factor` | Gỡ hai lớp cho người mất điện thoại và mã dự phòng. `409 own-account` |
| POST | `/api/sale-phases/{id}/access` | Presale: nhập mã `{accessCode}` một lần → `204`. `403 invalid-access-code` |
| POST, GET | `/api/sale-phases/{id}/registration` | Verified Fan: đăng ký (cần `X-Device-Id`) / xem kết quả → `{ "status": "PENDING" \| "WON" \| "LOST" }`. `409 registration-closed` |
| GET | `/api/sale-phases/{id}/lottery` | Công khai: `seedHash` (từ đầu), `seed` (sau khi bốc thăm), số người đăng ký |
| POST, GET | `/api/performances/{perfId}/queue` | Vào phòng chờ / xem chỗ của mình → `{ "state": "WAITING_FOR_OPEN" \| "WAITING" \| "ADMITTED", "ticket", "ahead", "etaSeconds", "pass", "passExpiresAt", "pollAfterMs" }` |
| GET | `/api/performances/{perfId}/queue/progress` | Công khai, cache 1 giây: `{ "admitted" }`. Tới lượt khi `admitted >= ticket`, lúc đó gọi lại `/queue` để lấy `pass` |

Chưa xác minh email thì giữ vé, vào hàng, dùng mã mời, đăng ký bốc thăm, mua vé bán lại và nhận vé tặng trả `403 email-not-verified` (không áp dụng ở chế độ dev).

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
nhưng không đủ ghế liền nhau), `422 orphan-seat` (kèm `seatIds`: các ghế lẻ sẽ bị bỏ lại; lấy thêm chúng hoặc dời sang bên), `422 limit-exceeded`, `403 sale-not-open` (cả khi suất chưa có đợt bán nào).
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
{ "voucherCode": "SUMMER26" }        # không bắt buộc
```
`201` → `{ "orderId", "holdId", "status": "RESERVED", "totalAmount", "discountAmount", "currency", "expiresAt", "serverTime", "items" }`.
Mở thanh toán là lời gọi riêng, xem §5.

Trạng thái `CONFIRMING` (P5): tiền đã về, đang chờ inventory xác nhận vé; client poll tiếp. `PAID` thành `TICKET_ISSUED` khi có mã QR, thường dưới
1 giây.

Checkout lại cùng hold → `200` với đơn cũ, kể cả khi Idempotency-Key khác. Key đã dùng cho hold khác →
`409 idempotency-key-reused`. `totalAmount` là số phải trả, đã trừ `discountAmount`.

Voucher: `422 voucher-invalid` (mã sai, hết hạn, không hợp với đơn), `409 voucher-exhausted`, `409 voucher-already-used`. Khi đó chưa có đơn nào,
gọi lại được không cần mã.

`expiresAt` của đơn **không vượt** `expiresAt` của hold (không kéo dài thời gian giữ vé
bằng cách tạo đơn). `410 hold-expired` nếu hold đã hết hạn.

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/orders/{orderId}` | Trạng thái đơn (client poll sau khi thanh toán) |
| GET | `/api/orders/{orderId}/tickets` | Vé của đơn → `{ "tickets": [{ "id", "performanceId", "priceZoneId", "seatId", "status", "qr" }] }`. Rỗng khi chưa có vé |
| GET | `/api/tickets/{ticketId}` | Một vé của mình, cùng dạng như trên. Vé mua lại chỉ xem được ở đây |
| GET | `/api/tickets/mine` | 200 vé mới nhất của mình, không có QR → `{ "tickets": [{ "id", "performanceId", "priceZoneId", "seatId", "status", "gifted" }] }` |
| GET | `/api/tickets/{ticketId}/qr.svg` | Ảnh mã QR |
| POST | `/api/orders/{orderId}/cancel` | Huỷ đơn chưa thanh toán, trả vé. Idempotent. `409 payment-in-progress` khi đang trả tiền |

## 5. Payment

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/orders/{orderId}/payments` | Mở giao dịch (hoặc lấy lại giao dịch đang mở) → `{ "paymentId", "orderId", "status", "amount", "currency", "redirectUrl" }`. Không cần `Idempotency-Key`. Đơn 0 đồng chốt luôn, `redirectUrl` là null. `410 order-expired`, `409 order-not-payable`, `503 gateway-unavailable` (gọi lại được) |

**Mock gateway** (package `payment.mockgateway`, giả lập VNPay/MoMo, cấu hình được):

| Method | Path | Mô tả |
|---|---|---|
| POST | `/mock-gateway/payments` | Tạo giao dịch theo `merchantRef` (idempotent), `notifyUrl` là nơi nhận webhook (trống = chính app này) → `providerTxnId`, `redirectUrl` |
| POST | `/mock-gateway/pay/{providerTxnId}?outcome=SUCCESS\|FAIL` | "User bấm trả tiền"; gateway gửi webhook |
| GET | `/mock-gateway/payments?merchantRef=` | Tra cứu trạng thái (đối soát) |
| POST | `/mock-gateway/refunds` | Hoàn `{refundRef, merchantRef, amount}`, idempotent theo `refundRef`; `amount` trống = phần còn lại. `409 not-refundable` nếu vượt số đã thu |
| POST | `/mock-gateway/payouts` | Chuyển tiền cho người bán vé, idempotent theo `merchantRef` |
| GET | `/mock-gateway/payouts?merchantRef=` | Tra cứu một khoản đã chuyển |
| GET | `/mock-gateway/statement?type=PAYMENT\|PAYOUT&from=&to=&after=&limit=` | Sao kê: mọi khoản đã đổi chủ, tạo trong `[from, to)`, tối đa 1.000 mỗi trang; `after` là `reference` cuối của trang trước |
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

## 5b. Sau khi bán (P6)

**Soát vé** (tài khoản role `GATE`):

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/gate/performances` | Các suất diễn tài khoản này được soát, từ hôm qua tới 30 ngày nữa, gần nhất trước → `{ "performances": [{ "id", "event", "venue", "startsAt", "status" }] }` |
| GET | `/api/gate/performances/{perfId}/bundle?since=` | Tải trước để soát vé khi mất mạng → `{ "keys": [{ "keyId", "publicKey" }], "revokedTicketIds", "used": [{ "by", "ticketIds", "at" }], "cursor", "complete", "asOf" }`. `at` là epoch millis. Gửi lại `cursor` vào `since` thì chỉ nhận phần mới, có thể trùng một ít; `complete: true` là trả lại từ đầu |
| POST | `/api/gate/check-ins` | 1–500 lượt quét, xem dưới. Idempotent theo `scanId` |

```http
POST /api/gate/check-ins
{ "performanceId": 1, "device": "gate-A3",
  "scans": [{ "scanId": "<uuid do máy sinh>", "qr": "AQ...", "scannedAt": "...", "admitted": false }] }
```
`admitted: true` khi máy đang offline và đã cho người đó vào. Trả về `results` theo đúng thứ tự, `result` là `ACCEPTED`, `ALREADY_USED` (kèm `usedAt`,
`usedBy`), `REVOKED`, `WRONG_PERFORMANCE`, `UNKNOWN_TICKET` hoặc `INVALID_QR`.

Mã QR là base64url của 109 byte: phiên bản (1) ‖ `keyId` (4) ‖ id vé (16) ‖ suất diễn (8) ‖ khu giá (8) ‖ ghế (8, 0 = vé đứng) ‖ chữ ký Ed25519 của
45 byte trước đó (64).

**Thông báo cho user:**

| Method | Path | Mô tả |
|---|---|---|
| PUT, DELETE | `/api/sale-phases/{id}/reminder` | Nhắc trước giờ mở bán. `409 sale-already-open` |
| PUT, DELETE | `/api/performances/{perfId}/restock-watch` | Báo một lần khi có vé trả lại hoặc vé bán lại (ADR-0022) |

**Admin:**

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/admin/vouchers` | `{code, percentOff \| amountOff, maxDiscount, minOrderAmount, performanceId, startsAt, endsAt, total}`. Ban tổ chức phải ghi `performanceId` của mình |
| GET | `/api/admin/vouchers/{code}` | Cả `remaining` |
| POST | `/api/admin/tickets/{ticketId}/revoke` | Thu hồi vé. `409 ticket-already-used` |
| GET | `/api/admin/performances/{perfId}/gate-report` | Số vé đã phát, đã vào, bị thu hồi, và các sự cố của máy offline |
| GET, PUT | `/mock-mail/config` | Email giả lập: `latencyMs`, `failureRate`, `maxPerSecond` |
| GET | `/mock-mail/inbox?to=` | Thư đã "gửi" tới một địa chỉ |

## 5c. Bán lại vé (ADR-0022)

**Người bán:**

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/tickets/{ticketId}/resale` | Đăng bán `{ "price" }` → `{ "listingId", "status", "closesAt", ... }`. Gửi lại cùng giá nhận tin cũ. `422 price-not-allowed` (kèm `maxPrice`), `409 ticket-not-usable`, `409 already-listed`, `409 resale-closed` |
| GET | `/api/resale/listings/mine` | 100 tin gần nhất của mình |
| DELETE | `/api/resale/listings/{listingId}` | Rút tin. Idempotent. `409 listing-reserved` khi đang có người mua, `409 listing-sold` |

**Người mua:**

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/performances/{perfId}/resale?priceZoneId=` | 100 tin rẻ nhất của khu giá này → `{ "listings": [{ "listingId", "priceZoneId", "seatId", "price", "currency", "closesAt" }] }` |
| POST | `/api/performances/{perfId}/resale/orders` | Giữ vé rẻ nhất: `{ "priceZoneId", "maxPrice" }`. `409 no-listing` |
| POST | `/api/resale/listings/{listingId}/orders` | Giữ đúng tin này. `409 listing-unavailable`, `409 own-listing` |
| POST | `/api/resale/orders/{orderId}/payments` | Như `/api/orders/{orderId}/payments` |
| GET | `/api/resale/orders/{orderId}` | `{ "status", "price", "expiresAt", "ticketId" }`; `ticketId` có khi `PAID` |
| POST | `/api/resale/orders/{orderId}/cancel` | Như huỷ đơn thường |

Hai lời gọi giữ vé cần `Idempotency-Key`, trả `201` (hoặc `200` khi gửi lại) và có thể báo `422 limit-exceeded`. Đơn sống 10 phút, không quá giờ đóng chợ.

**Ban tổ chức:**

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/admin/performances/{perfId}/resale-report` | Số tin đang mở, đang giữ, đã bán, tổng tiền, và `withheldPayouts`: người bán có mã cũ đã dùng ở cổng |
| POST | `/api/admin/resale/payouts/{orderId}/approve` | Cho trả một khoản đang treo. `409 payout-not-withheld` |

## 5c'. Tặng vé (ADR-0028)

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/tickets/{ticketId}/transfer` | Mời `{ "email" }` nhận vé → `201`. `422 recipient-not-found`, `409 already-offered`, `409 gifted-ticket` (vé được tặng chỉ trả lại được cho người đã mua), `409 ticket-not-usable`, `409 transfer-closed` (2 giờ trước giờ diễn) |
| GET | `/api/transfers` | Lời mời gửi đi và nhận được → `{ "transfers": [{ "id", "performanceId", "incoming", "other", "status", "ticketId" }] }` |
| POST | `/api/transfers/{id}/accept` | Nhận vé: vé cũ chết, vé mới thuộc về mình. `409 ticket-being-sold`, `409 performance-cancelled`, `409 transfer-<trạng thái>` |
| POST | `/api/transfers/{id}/decline` | Từ chối → `204` |
| DELETE | `/api/transfers/{id}` | Rút lời mời → `204` |

## 5d. Huỷ, dời suất diễn và trả vé (ADR-0026)

**Người giữ vé:**

| Method | Path | Mô tả |
|---|---|---|
| GET | `/api/performances/{perfId}/refund-window` | `{ "closesAt", "feePercent" }`. `404` nếu chưa từng mở |
| POST | `/api/tickets/{ticketId}/refund` | Trả một vé → `{ "ticketId", "amount", "fee", "currency", "status" }`; `status` là `PENDING` rồi `SENT` khi cổng đã nhận lệnh hoàn. Idempotent. `409 returns-closed`, `409 ticket-not-usable`, `409 ticket-being-sold`, `409 performance-cancelled` (được hoàn tự động) |
| GET | `/api/tickets/{ticketId}/refund` | Xem lại kết quả đó |

Suất diễn đã huỷ: giữ vé trả `403 sale-not-open`; checkout, mở thanh toán và đăng bán lại trả `409 performance-cancelled`.

**Ban tổ chức:**

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/admin/performances/{perfId}/cancel` | `{ "reason" }` → `202`: đã ngừng bán, hoàn tiền chạy tiếp phía sau. Khách đọc được `reason`. Gọi lại thì nhận kết quả lần đầu. `409 performance-over` sau giờ diễn 12 tiếng |
| POST | `/api/admin/performances/{perfId}/reschedule` | `{ "startsAt", "refundUntil", "reason" }` → `202`. Mở luôn cửa sổ trả vé không mất phí. `409 performance-started`, `409 same-time`, `409 performance-changed` |
| GET | `/api/admin/performances/{perfId}/changes` | Các lần huỷ, dời; `doneAt` null là còn việc |
| PUT | `/api/admin/performances/{perfId}/refund-window` | `{ "closesAt", "feePercent" }`, muộn nhất 2 giờ trước giờ diễn. Đặt giờ ở quá khứ là đóng lại |

## 6. Vận hành / dev

| Method | Path | Mô tả |
|---|---|---|
| GET | `/actuator/prometheus` | Metrics |
| GET | `/actuator/health` | Health |
| GET | `/api/admin/dashboard/performances` | Số liệu bán vé của các suất diễn mình quản lý, gần thời gian thực (service `dashboard`, cổng riêng, ADR-0020) |
| GET | `/api/admin/dashboard/performances/{perfId}?minutes=60` | Tổng, từng khu giá, doanh thu theo phút, và nhịp CDC gần nhất để biết số liệu có đang trễ không |
| GET | `/dashboard` | Trang xem trên trình duyệt (service `dashboard`) |
| GET | `/api/admin/invariants/{perfId}` | Chạy các câu kiểm tra invariant, trả JSON (giống `scripts/check-invariants.sql`) |

**Đối chiếu với sao kê của cổng thanh toán (ADR-0025):**

| Method | Path | Mô tả |
|---|---|---|
| POST | `/api/admin/statement-checks` | Chạy ngay `{from, to}` (tối đa 31 ngày), trả kết quả khi xong: `transactions`, `applied`, `issues`, `unverified`… `409 check-running`, `503 gateway-unavailable` (thiếu sao kê thì không kết luận gì). Job tự chạy mỗi giờ cho 24 giờ gần nhất |
| GET | `/api/admin/statement-checks?limit=` | Các lần chạy gần nhất |
| GET | `/api/admin/payment-issues?open=true&after=&limit=` | Các khoản lệch: `direction`, `reference`, `kind`, số tiền và trạng thái ở hai bên |
| POST | `/api/admin/payment-issues/refund` | Duyệt hoàn `{references: […≤500]}` → `{refunded, failed: [{reference, reason}]}`. Chỉ hoàn được `UNKNOWN` và `REFUND_NOT_DONE`. `reason`: `issue-not-found`, `not-refundable`, `issue-changed` (chạy đối chiếu lại rồi quyết định lại), hoặc mã lỗi của cổng |
