# 03 — Sequence diagrams

> Trạng thái: **draft v1** (2026-12-21). Mô tả bản P1/P3 (monolith, DB là nguồn sự thật).
> Bản Redis/Kafka (P2 v3): xem ADR-0008. Bản tách service (P5): mục 4.

## 1. Mua vé có ghế (happy path)

```mermaid
sequenceDiagram
    autonumber
    actor U as User
    participant API as API (monolith)
    participant CAT as catalog
    participant CMP as campaign
    participant INV as inventory
    participant ORD as order
    participant PAY as payment
    participant GW as Mock gateway
    participant DB as PostgreSQL

    U->>API: GET /performances/{id}/seat-map
    API->>CAT: layout (cache)
    U->>API: GET /performances/{id}/availability, /prices
    API->>INV: ghế không trống
    U->>API: POST /performances/{id}/holds {seatIds} + Idempotency-Key
    API->>CMP: đợt bán đang mở? (theo now() server)
    API->>INV: đọc trạng thái ghế, không lock → đã mất thì 409 ngay
    API->>DB: BEGIN
    API->>DB: INSERT hold, hold_item
    API->>CMP: UPDATE user_purchase SET quantity = quantity + n WHERE quantity + n <= limit
    API->>INV: UPDATE seat_inventory SET status='HELD', hold_id=:h<br/>WHERE perf=:p AND seat_id IN (:ids) AND status='AVAILABLE'
    alt số dòng cập nhật == số ghế yêu cầu
        API->>DB: COMMIT
        API-->>U: 201 {holdId, expiresAt = now()+10'}
    else thiếu ghế
        API->>DB: ROLLBACK (all-or-nothing)
        API-->>U: 409 seat-unavailable
    end

    U->>API: POST /holds/{holdId}/checkout + Idempotency-Key
    API->>ORD: tạo đơn RESERVED (hold_id UNIQUE), expires_at <= hold.expires_at,<br/>giá tính theo lúc giữ vé (ADR-0023)
    ORD->>PAY: initiate(order)
    PAY->>GW: POST /mock-gateway/payments
    GW-->>PAY: providerTxnId, redirectUrl
    PAY->>DB: INSERT payment INITIATED
    ORD->>DB: CAS RESERVED → PAYMENT_PROCESSING
    API-->>U: 201 {orderId, redirectUrl}

    U->>GW: trả tiền (redirectUrl)
    GW->>API: POST /payments/webhooks/mock {eventId, SUCCEEDED}
    API->>PAY: xem luồng 2
    U->>API: GET /orders/{id} (poll)
    API-->>U: PAID → TICKET_ISSUED
```

Điểm chính:

- Một câu `UPDATE ... WHERE status='AVAILABLE'` vừa kiểm tra vừa ghi → không có khoảng hở
  giữa đọc và ghi (khác với v0 ngây thơ). So `rowsUpdated` với số ghế để quyết định.
- Thứ tự khoá: hold → quota → ghế, ghế khoá sau cùng để giữ lock ngắn nhất. Trong một câu `UPDATE`, Postgres khoá các ghế
  theo thứ tự quét, thường là `seat_id` tăng dần nhưng không được đảm bảo; nếu deadlock thì chạy lại transaction.
- Bộ đếm `user_purchase` cập nhật trong cùng transaction → invariant #2.

## 2. Thanh toán: webhook trùng / trễ / mất

```mermaid
sequenceDiagram
    autonumber
    participant GW as Mock gateway
    participant PAY as payment
    participant ORD as order
    participant INV as inventory
    participant DB as PostgreSQL
    participant REC as Reconciler (job)

    GW->>PAY: webhook {eventId=e1, SUCCEEDED}
    PAY->>PAY: verify HMAC, amount
    PAY->>DB: INSERT payment_webhook_event (e1) ON CONFLICT DO NOTHING
    alt event mới
        PAY->>DB: BEGIN
        PAY->>DB: UPDATE payment SET status='SUCCEEDED' WHERE id=:p AND status='INITIATED'
        PAY->>ORD: markPaid(order)
        ORD->>DB: CAS PAYMENT_PROCESSING → PAID
        alt CAS thành công
            ORD->>INV: confirm(hold): seat HELD → SOLD, hold → CONVERTED
            PAY->>DB: COMMIT
        else đơn đã EXPIRED (webhook đến sau khi hết hạn)
            PAY->>DB: COMMIT payment SUCCEEDED, đánh dấu cần hoàn tiền
            Note over PAY: Thử giữ lại ghế nếu còn AVAILABLE,<br/>nếu không → refund tự động
        end
        PAY-->>GW: 200
    else event trùng
        PAY-->>GW: 200 (không làm gì)
    end

    Note over REC: Webhook mất: mỗi phút quét payment INITIATED > 2'<br/>→ GET /mock-gateway/payments/{txn} → áp kết quả như webhook
    REC->>GW: tra cứu trạng thái
    REC->>PAY: applyResult(...) (cùng code path, cùng CAS)
```

- Cài đặt thực tế ([ADR-0011](../adr/0011-payment-webhook-and-reconciliation.md)) khác sơ đồ: khử trùng webhook nằm trong cùng
  transaction với việc xử lý; đối soát sau 1 phút, mỗi 30 giây; vé đã thu hồi thì luôn hoàn tiền, không thử giữ lại.

## 3. Hết hạn hold / đơn

```mermaid
sequenceDiagram
    autonumber
    participant SW as Sweeper (@Scheduled, mỗi 5s)
    participant INV as inventory
    participant ORD as order
    participant CMP as campaign
    participant DB as PostgreSQL

    SW->>DB: SELECT id FROM hold WHERE status='ACTIVE' AND expires_at < now()<br/>ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED
    loop mỗi hold (một transaction / hold)
        SW->>DB: CAS hold ACTIVE → EXPIRED (0 dòng → bỏ qua, đã có người xử lý)
        SW->>ORD: đơn gắn với hold (nếu có): CAS RESERVED|PAYMENT_PROCESSING → EXPIRED
        alt đơn đang PAYMENT_PROCESSING và payment còn INITIATED
            Note over SW: Gia hạn ân hạn (grace 2') để tránh nhả ghế<br/>trong khi tiền đang về — sau grace mới expire
        end
        SW->>INV: UPDATE seat_inventory SET status='AVAILABLE', hold_id=NULL<br/>WHERE hold_id=:h AND status='HELD'
        SW->>INV: GA: UPDATE ga_inventory SET available = available + :q
        SW->>CMP: UPDATE user_purchase SET quantity = quantity - :n
    end
```

- Cài đặt thực tế (`HoldSweeper`): xử lý theo **lô** 500 hold / transaction — một câu `UPDATE hold ... RETURNING id`
  thay cho CAS từng hold, rồi trả kho bằng một câu `UPDATE ... FROM (SELECT ... GROUP BY)`. Ngữ nghĩa giống sơ đồ, ít round-trip hơn.
- `FOR UPDATE SKIP LOCKED` cho phép chạy nhiều instance sweeper song song không giẫm nhau.
- Tất cả bước cho một hold trong một transaction; CAS hold ở đầu đảm bảo chạy lặp không trả
  kho hai lần (hold không còn ACTIVE → không làm gì). User huỷ hold (`DELETE /holds/{id}`) đi
  cùng code path, chỉ khác trạng thái đích `RELEASED`.
- Đơn: `order` có sweeper riêng thay vì nằm chung transaction như sơ đồ, vì `inventory` không được phụ thuộc `order`. Ân hạn
  đi qua interface `HoldExpiryGuard` (ADR-0010).
- P2 v3 thêm Redis TTL làm cơ chế thứ hai; sweeper DB vẫn là lưới an toàn (HANDOFF §9).

## 4. Tiền về khi chạy tách service (P5, ADR-0016)

```mermaid
sequenceDiagram
    autonumber
    participant GW as Mock gateway
    participant CORE as core (payment + order)
    participant CDB as DB core
    participant K as Kafka
    participant INV as inventory
    participant IDB as DB inventory

    GW->>CORE: webhook SUCCEEDED
    CORE->>CDB: một transaction: payment RECEIVED, đơn CONFIRMING,<br/>outbox CONFIRM_SALE
    CORE-->>GW: 200
    CORE->>K: relay gửi outbox, Kafka nhận xong mới xoá
    K->>INV: CONFIRM_SALE {orderId, holdId}
    INV->>IDB: CAS hold ACTIVE → CONVERTED
    INV->>K: {orderId, sold}, rồi mới commit offset
    K->>CORE: câu trả lời
    alt sold = true
        CORE->>CDB: đơn PAID, payment SUCCEEDED
    else vé đã bị thu hồi
        CORE->>CDB: đơn EXPIRED, payment REFUND_PENDING
        CORE->>GW: hoàn tiền
    end
    Note over CORE: Đơn CONFIRMING quá 30 giây → gửi lại lệnh.<br/>Lệnh và câu trả lời trùng đều không đổi gì.
```

- Huỷ đơn và đơn hết hạn: cùng outbox, lệnh `RELEASE_HOLD`, không cần câu trả lời. Vé về kho trễ hơn lúc đơn đóng một chút.

## 5. Phát vé và soát vé (P6, ADR-0018)

```mermaid
sequenceDiagram
    autonumber
    participant JOB as Job phát vé (0,5 giây)
    participant DB as PostgreSQL
    participant GATE as Máy quét
    participant API as API

    JOB->>DB: một transaction: khoá đơn PAID (SKIP LOCKED),<br/>ghi vé đã ký, ghi email, đơn → TICKET_ISSUED
    GATE->>API: tải bundle: khoá công khai, vé bị thu hồi, vé đã dùng<br/>(có mạng thì mỗi 5 giây hỏi phần mới)
    alt có mạng
        GATE->>API: check-in {scanId, qr}
        API->>DB: khoá dòng vé, ISSUED → CHECKED_IN
        API-->>GATE: ACCEPTED hoặc ALREADY_USED
    else mất mạng
        GATE->>GATE: chữ ký đúng, chưa quét ở máy này,<br/>không có trong danh sách đã tải → cho vào
        Note over GATE: có mạng lại
        GATE->>API: lô các lượt đã cho vào (gửi lại được)
        API->>DB: vé đã dùng ở máy khác → ghi sự cố
    end
```

## 6. Bán lại vé (ADR-0022)

```mermaid
sequenceDiagram
    autonumber
    participant B as Người mua
    participant API as API
    participant DB as PostgreSQL
    participant GW as Mock gateway
    participant GATE as Cổng

    B->>API: giữ vé rẻ nhất {priceZoneId, maxPrice}
    API->>DB: quota người mua, tin rẻ nhất ACTIVE → RESERVED (SKIP LOCKED), đơn
    B->>API: mở thanh toán
    B->>GW: trả tiền
    GW->>API: webhook SUCCEEDED (cùng đường với đơn thường)
    alt vé cũ còn dùng được
        API->>DB: một transaction: vé cũ REISSUED, vé mới, tin SOLD,<br/>đơn PAID, khoản phải trả người bán, hai email
        GATE->>API: bundle có thêm mã cũ trong danh sách vé chết
    else người bán đã vào cửa, hoặc đơn quá hạn
        API->>DB: payment REFUND_PENDING
        API->>GW: hoàn tiền
    end
    Note over API: 24 giờ sau buổi diễn: mã cũ không có sự cố ở cổng<br/>→ chuyển tiền cho người bán, ngược lại → WITHHELD
```
