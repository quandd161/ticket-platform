# 01 — Data model

> Trạng thái: **draft v1** (2026-12-21). Áp dụng cho P1–P3. Các thay đổi sau P3 ghi bằng ADR.
> DB: PostgreSQL. Tiền lưu `BIGINT` theo đơn vị nhỏ nhất (VND → đồng), không dùng float.
> Thời gian lưu `TIMESTAMPTZ`, luôn lấy từ server/DB (`now()`), không tin client.

> **ID nói nó thuộc cụm nào khi chạy nhiều vùng (ADR-0024).** Số: `cụm × 10^12 + n`. UUID: version 8, hai chữ số hex sau version là số cụm (`xxxxxxxx-xxxx-8CCx-…`).
> Chỉ có một vùng thì vẫn là sequence bình thường và UUIDv7. Bảng không có thêm cột nào; V17 chỉ thêm `mock_gateway_payment.notify_url`.

## 1. Tổng quan theo module

```mermaid
erDiagram
    VENUE ||--o{ SECTION : has
    SECTION ||--o{ SEAT : has
    EVENT ||--o{ PERFORMANCE : has
    VENUE ||--o{ PERFORMANCE : hosts
    PERFORMANCE ||--o{ PRICE_ZONE : defines
    PERFORMANCE ||--o{ SALE_PHASE : sells_in
    PERFORMANCE ||--o{ SEAT_INVENTORY : "1 dòng / ghế"
    PERFORMANCE ||--o{ GA_INVENTORY : "1 dòng / khu đứng"
    PRICE_ZONE ||--o{ SEAT_INVENTORY : prices
    PRICE_ZONE ||--o{ GA_INVENTORY : prices
    HOLD ||--o{ HOLD_ITEM : contains
    HOLD ||--o| ORDERS : "checkout"
    ORDERS ||--o{ ORDER_ITEM : contains
    ORDERS ||--o{ PAYMENT : paid_by
    ORDER_ITEM ||--o{ TICKET : issues
```

| Module (package) | Bảng sở hữu | Ghi chú |
|---|---|---|
| `catalog` | `venue`, `section`, `seat`, `event`, `performance`, `price_zone` | Read-heavy, gần như bất biến sau khi publish |
| `identity` | `user_account` | Tài khoản; `user_id` ở module khác không có FK tới đây |
| `waitingroom` | `waiting_room` | Cấu hình; hàng đợi ở Redis (`wr:*`) |
| `campaign` | `sale_phase`, `sale_phase_access`, `sale_phase_registration` | Presale, Verified Fan (ADR-0013) |
| `inventory` ⭐ | `seat_inventory`, `ga_inventory`, `ga_inventory_bucket`, `hold`, `hold_item`, `user_purchase` | Lõi contention |
| `order` | `orders`, `order_item` | State machine đơn |
| `payment` | `payment`, `payment_webhook_event` | Idempotent theo `provider_event_id` |
| `promotion` | `voucher`, `voucher_redemption` | Kho nóng thứ hai (ADR-0017) |
| `ticketing` | `ticket`, `gate_incident` | Vé QR, soát vé (ADR-0018) |
| `notification` | `notification`, `restock_watch` | Hàng đợi gửi email (ADR-0019) |
| `remote` | `outbox_event` | Transactional outbox, chỉ khi chạy tách service (P5) |
| `dashboard` | không có | Đọc `orders`, `ticket` và catalog qua CDC, giữ tổng trong Kafka Streams (ADR-0020). Chỉ `cdc_heartbeat` là bảng của nó, do Debezium ghi |

Chạy tách service (ADR-0016): DB `inventory` chứa bảng của `inventory`, DB `queue` chứa `waiting_room`, DB `core` chứa phần còn lại.

**Quy tắc ranh giới module:** module chỉ ghi vào bảng của mình. Đọc chéo qua API Java của
module khác (Spring Modulith kiểm tra). Không có foreign key chéo module trỏ vào bảng *nóng*
(`seat_inventory`, `ga_inventory`) để P5 tách service không phải gỡ FK — chỉ giữ FK trong
cùng module. FK chéo module tới bảng tĩnh của `catalog` được phép trong P1–P4.

## 2. Catalog

```sql
venue        (id BIGSERIAL PK, name TEXT, city TEXT, created_at)
section      (id BIGSERIAL PK, venue_id FK, code TEXT, name TEXT,
              kind TEXT CHECK (kind IN ('SEATED','GA')),   -- GA = khu đứng, vé theo số lượng
              capacity INT,                                 -- với GA: sức chứa; SEATED: = số ghế
              UNIQUE (venue_id, code))
seat         (id BIGSERIAL PK, section_id FK, row_label TEXT, seat_number INT,
              x INT, y INT,                                 -- toạ độ vẽ seat map
              UNIQUE (section_id, row_label, seat_number))
event        (id BIGSERIAL PK, name TEXT, description TEXT, organizer TEXT,
              status TEXT CHECK (status IN ('DRAFT','PUBLISHED','CANCELLED')))
performance  (id BIGSERIAL PK, event_id FK, venue_id FK, starts_at TIMESTAMPTZ,
              status TEXT CHECK (status IN ('SCHEDULED','ON_SALE','SOLD_OUT','ENDED','CANCELLED')))
price_zone   (id BIGSERIAL PK, performance_id FK, code TEXT, name TEXT,
              price BIGINT CHECK (price >= 0), currency CHAR(3) DEFAULT 'VND',
              UNIQUE (performance_id, code))          -- price: giá gốc
price_change (price_zone_id FK, effective_at TIMESTAMPTZ, price BIGINT CHECK (price >= 0), reason TEXT, created_at,   -- V16
              PRIMARY KEY (price_zone_id, effective_at))
pricing_rule (price_zone_id PK FK, performance_id, capacity INT, min_price, max_price, max_step_percent INT, interval_seconds INT,   -- V16, module pricing
              sell_out_by TIMESTAMPTZ, last_run_at TIMESTAMPTZ, last_sold BIGINT)
```

- **Giá đang có hiệu lực** là dòng `price_change` mới nhất có `effective_at <= now`, không có dòng nào thì là giá gốc. Bảng chỉ ghi thêm và `effective_at` luôn ở
  tương lai lúc ghi, nên giá của một thời điểm đã qua không bao giờ đổi (ADR-0023).
- Layout ghế (`section`, `seat`) thuộc **venue**, dùng lại cho nhiều suất diễn.
- Giá thuộc **performance**: cùng ghế, suất khác có thể giá khác. Ghế → khu giá được gán
  trong `seat_inventory.price_zone_id`.

## 3. Campaign

```sql
sale_phase   (id BIGSERIAL PK, performance_id FK, kind TEXT CHECK (kind IN ('PRESALE','VERIFIED_FAN','GENERAL')),
              starts_at TIMESTAMPTZ, ends_at TIMESTAMPTZ,
              per_user_limit INT CHECK (per_user_limit > 0),
              access_code_hash TEXT NULL,                    -- PRESALE
              CHECK (ends_at > starts_at))
              registration_ends_at, winner_count, lottery_seed, drawn_at   -- V8: VERIFIED_FAN
              -- V8: EXCLUDE chặn hai đợt bất kỳ của cùng suất chồng thời gian
sale_closed  (performance_id PK, closed_at)               -- V19: suất diễn đã huỷ thì không còn đợt bán nào, kể cả đợt tạo sau
sale_phase_access(sale_phase_id, user_id, granted_at, PRIMARY KEY (sale_phase_id, user_id))   -- V8: ai được mua đợt không mở rộng
sale_phase_registration(sale_phase_id, user_id, device_id, registered_at, PRIMARY KEY (sale_phase_id, user_id))
user_purchase(user_id BIGINT, sale_phase_id BIGINT, quantity INT CHECK (quantity >= 0), per_user_limit INT,   -- V11: thuộc inventory, bỏ FK
              PRIMARY KEY (user_id, sale_phase_id))          -- bộ đếm cho invariant #2
```

`user_purchase.quantity` = tổng vé user đang giữ + đã mua trong đợt. Tăng khi tạo hold
(`UPDATE ... SET quantity = quantity + :n WHERE quantity + :n <= :limit`), giảm khi hold
hết hạn/huỷ. Một câu UPDATE có điều kiện → không cần lock riêng. Chi tiết và bản v3 (bộ đếm ở Redis): ADR-0009.

## 4. Inventory ⭐

```sql
seat_inventory (performance_id BIGINT, seat_id BIGINT, price_zone_id BIGINT,
                section_id BIGINT, row_no INT, seat_number INT,   -- V7: chép từ catalog, để tìm ghế liền nhau
                status TEXT CHECK (status IN ('AVAILABLE','HELD','SOLD','BLOCKED')),
                hold_id UUID NULL, order_id UUID NULL,
                version INT NOT NULL DEFAULT 0,
                updated_at TIMESTAMPTZ,
                PRIMARY KEY (performance_id, seat_id),
                CHECK ((status = 'HELD') = (hold_id IS NOT NULL)))

ga_inventory   (id BIGSERIAL PK, performance_id BIGINT, section_id BIGINT, price_zone_id BIGINT,
                total INT CHECK (total >= 0),
                available INT,          -- KHÔNG có CHECK (available >= 0) ở v0 để tái hiện oversell
                version INT NOT NULL DEFAULT 0,
                UNIQUE (performance_id, section_id))

ga_inventory_bucket (ga_inventory_id BIGINT FK, bucket_no SMALLINT, -- P2 v2c (V3 migration)
                available INT CHECK (available >= 0),
                PRIMARY KEY (ga_inventory_id, bucket_no))
                -- vé còn = ga_inventory.available + sum(bucket.available); kho bucket thì dòng chính = 0

hold           (id UUID PK, performance_id BIGINT, user_id BIGINT, sale_phase_id BIGINT,
                status TEXT CHECK (status IN ('ACTIVE','CONVERTED','EXPIRED','RELEASED')),
                idempotency_key TEXT, expires_at TIMESTAMPTZ, created_at TIMESTAMPTZ,
                order_id UUID NULL,              -- V5: đơn đã checkout hold này; khác NULL → phải huỷ qua đơn
                UNIQUE (user_id, idempotency_key))
                -- index (status, expires_at) WHERE status = 'ACTIVE'  → sweeper

hold_item      (id BIGSERIAL PK, hold_id UUID FK,
                seat_id BIGINT NULL,             -- vé có ghế
                ga_inventory_id BIGINT NULL,     -- vé đứng
                quantity INT CHECK (quantity >= 0), -- bớt dần khi vé được trả lại (V20); dòng 0 vẫn ở lại
                bucket_no SMALLINT NULL,         -- v2c: trừ ở bucket nào, để trả kho về đúng chỗ
                CHECK ((seat_id IS NULL) <> (ga_inventory_id IS NULL)))

returned_ticket (ticket_id UUID PK, hold_id UUID, returned_at)    -- V20: mỗi vé đã bán chỉ về kho một lần (ADR-0026)
```

Lựa chọn thiết kế:

- **Một dòng / ghế / suất** trong `seat_inventory` thay vì sinh dòng khi bán: trạng thái ghế
  luôn tồn tại, hold ghế = một `UPDATE ... WHERE status='AVAILABLE'`, đếm invariant dễ.
  50.000 ghế × N suất là nhỏ với Postgres.
- **Vị trí ghế được chép sang `seat_inventory`** (V7). `inventory` không được đọc bảng của `catalog`, còn vị trí thì không
  đổi sau khi tạo suất diễn, nên bản chép không bị lệch.
- `hold` là khoá tạm trên kho (thuộc `inventory`); `orders` là ý định mua (thuộc `order`).
  Tách ra vì vòng đời khác nhau: hold có thể hết hạn khi chưa có đơn; ở P5 inventory thành
  service riêng.
- `ga_inventory.available` là counter → điểm nóng nhất (một dòng bị hàng nghìn request
  cùng ghi). Đây là chỗ P2 trình diễn v0 → v3; ở v2+ thêm `CHECK (available >= 0)`.
  v2c chia counter thành N dòng `ga_inventory_bucket` (ADR-0007).
- UUID cho `hold`/`orders` vì client/worker có thể sinh trước (idempotent, P2 v3 khi ghi
  DB bất đồng bộ). Dùng UUIDv7 (có thứ tự thời gian) để tránh phân mảnh B-tree.

## 5. Order

```sql
orders     (id UUID PK, user_id BIGINT, performance_id BIGINT, sale_phase_id BIGINT,
            hold_id UUID UNIQUE,                 -- một hold → tối đa một đơn
            status TEXT CHECK (status IN ('PENDING','RESERVED','PAYMENT_PROCESSING','CONFIRMING','PAID',   -- V12: CONFIRMING
                                          'TICKET_ISSUED','EXPIRED','CANCELLED','PAYMENT_FAILED','REFUNDED')),
            total_amount BIGINT, discount_amount BIGINT, currency CHAR(3),   -- total đã trừ discount (V13)
            paid_at TIMESTAMPTZ NULL,            -- lúc thành PAID, cho dashboard (V14)
            refunded_amount BIGINT DEFAULT 0,    -- tiền các vé đã trả lại (V19); doanh thu = total_amount - refunded_amount
            held_at TIMESTAMPTZ NULL,            -- lúc giữ vé, quyết định giá (V16); NULL = đơn cũ
            idempotency_key TEXT, expires_at TIMESTAMPTZ,
            version INT NOT NULL DEFAULT 0, created_at, updated_at,
            UNIQUE (user_id, idempotency_key))
order_item (id BIGSERIAL PK, order_id UUID FK, seat_id BIGINT NULL, ga_inventory_id BIGINT NULL,
            price_zone_id BIGINT, unit_price BIGINT, quantity INT,
            returned INT CHECK (returned BETWEEN 0 AND quantity))   -- V19
```

Chuyển trạng thái luôn bằng **compare-and-set**:
`UPDATE orders SET status=:to, version=version+1 WHERE id=:id AND status=:from` — 0 dòng
cập nhật = đã có người xử lý trước (idempotent, an toàn khi webhook trùng).

## 6. Payment

```sql
payment               (id UUID PK, kind TEXT CHECK (kind IN ('ORDER','RESALE')), order_id UUID,   -- V15: đơn thường hoặc resale_order
                       provider TEXT, provider_txn_id TEXT NULL,   -- ghi trước khi gọi cổng
                       amount BIGINT, currency CHAR(3), redirect_url TEXT NULL, refund_reason TEXT NULL,
                       status TEXT CHECK (status IN ('INITIATED','RECEIVED','SUCCEEDED','FAILED','REFUND_PENDING','REFUNDED')),
                       refund_requested BIGINT, refunded BIGINT,   -- V19: CHECK (refunded <= refund_requested AND refund_requested <= amount)
                       created_at, updated_at,
                       UNIQUE (provider, provider_txn_id))
                       -- partial unique: một đơn chỉ có một payment SUCCEEDED (invariant #4)
                       -- và chỉ một payment INITIATED (V6). Chi tiết: ADR-0011
payment_webhook_event (provider TEXT, provider_event_id TEXT, payload JSONB,
                       received_at TIMESTAMPTZ, processed_at TIMESTAMPTZ NULL,
                       PRIMARY KEY (provider, provider_event_id))   -- khử trùng webhook
refund                (id UUID PK, payment_id FK, user_id, amount BIGINT CHECK (amount > 0), reason,   -- V19 (ADR-0026)
                       status TEXT CHECK (status IN ('PENDING','DONE')), created_at, done_at NULL)
                       -- hoàn khoản đã nhận. Trả một vé thì id = id vé, nên mỗi vé hoàn tối đa một lần
```

Đối chiếu với sao kê của cổng (V18, [ADR-0025](../adr/0025-gateway-statement.md)):

```sql
statement_run  (id, from_at, to_at, status TEXT CHECK (status IN ('RUNNING','DONE','FAILED')), started_at, heartbeat_at, finished_at NULL,
                transactions, other_cells, collected, refunded, paid_out, applied, issues, unverified)
                -- partial unique: mỗi lúc một lần chạy RUNNING; im lặng quá 2 phút thì coi là chết
statement_line (reference UUID PK, amount, refunded, currency, status)
                -- UNLOGGED: bản sao kê của lần đang chạy, nạp lại từ đầu mỗi lần
payment_issue  (direction TEXT CHECK (direction IN ('IN','OUT')), reference UUID,   -- payment.id | resale_order.id, có thể không tồn tại ở đây
                kind TEXT, order_id NULL, our_status NULL, our_amount NULL, our_refunded NULL,
                gateway_status NULL, gateway_amount NULL, gateway_refunded NULL, currency,
                found_at, checked_at, resolved_at NULL, resolution NULL CHECK (resolution IN ('REFUNDED','GONE')), resolved_by NULL,
                PRIMARY KEY (direction, reference))
```

`payment.id` bắt đầu bằng giờ tạo, nên lọc payment theo thời gian dùng khoá chính (`Ids.firstAt`), không cần index theo `created_at`.

## 7. Sau khi bán (P6, V13) & Outbox

```sql
voucher            (id BIGINT PK, code TEXT UNIQUE, performance_id NULL, percent_off | amount_off, max_discount, min_order_amount,
                    starts_at, ends_at, total INT, remaining INT CHECK (remaining BETWEEN 0 AND total))
voucher_redemption (order_id UUID PK, voucher_id, user_id, discount, redeemed_at, released_at NULL)   -- không FK tới voucher (ADR-0017)
                    -- UNIQUE (voucher_id, user_id) WHERE released_at IS NULL
ticket       (id UUID PK, order_id, order_item_id, serial INT, user_id, performance_id, price_zone_id, seat_id NULL,
              qr TEXT, status TEXT CHECK (status IN ('ISSUED','CHECKED_IN','VOID','REISSUED')), issued_at,
              replaces UUID NULL UNIQUE,         -- V15: vé mới sau khi đổi chủ trỏ về vé cũ (REISSUED)
              scan_id UUID NULL, checked_in_at, checked_in_by,
              )
              -- UNIQUE (order_item_id, serial) WHERE status <> 'REISSUED'
              -- UNIQUE (performance_id, seat_id) WHERE status NOT IN ('VOID','REISSUED') AND seat_id IS NOT NULL
gate_incident (scan_id UUID PK, ticket_id, performance_id, device, reason, scanned_at, recorded_at)
notification  (id UUID PK, user_id, priority SMALLINT, dedup_key TEXT UNIQUE, subject, body,
               status TEXT CHECK (status IN ('PENDING','SENT','FAILED','EXPIRED')), send_at, expires_at NULL, attempts, last_error, sent_at)
restock_watch (performance_id, user_id, created_at, PRIMARY KEY (performance_id, user_id))
outbox_event (id UUID PK, aggregate_type TEXT, aggregate_id TEXT, event_type TEXT,
              payload JSONB, created_at TIMESTAMPTZ)   -- gửi xong thì xoá
```

## 7b. Bán lại vé (V15, ADR-0022)

```sql
resale_listing (id UUID PK, ticket_id, seller_id, performance_id, price_zone_id, seat_id NULL, price BIGINT CHECK (price > 0), currency,
                status TEXT CHECK (status IN ('ACTIVE','RESERVED','SOLD','CANCELLED')), closes_at, created_at, updated_at)
                -- UNIQUE (ticket_id) WHERE status <> 'CANCELLED'
                -- INDEX (performance_id, price_zone_id, price, id) WHERE status = 'ACTIVE'  → xem chợ, lấy vé rẻ nhất
resale_order   (id UUID PK, listing_id FK, buyer_id, performance_id, price, currency,
                status TEXT CHECK (status IN ('RESERVED','PAYING','PAID','EXPIRED','CANCELLED','REFUNDED')),   -- V19: REFUNDED
                idempotency_key, expires_at, new_ticket_id UUID NULL UNIQUE, created_at, updated_at,
                UNIQUE (buyer_id, idempotency_key))
                -- UNIQUE (listing_id) WHERE status IN ('RESERVED','PAYING','PAID')
resale_quota   (user_id, performance_id, quantity INT CHECK (quantity >= 0), PRIMARY KEY (user_id, performance_id))
resale_payout  (order_id UUID PK FK, seller_id, amount, currency, status TEXT CHECK (status IN ('PENDING','WITHHELD','APPROVED','PAID','CANCELLED')), due_at, updated_at)
```

## 7c. Huỷ, dời suất diễn và trả vé (V19, ADR-0026)

```sql
performance_change (id BIGINT PK, performance_id, kind TEXT CHECK (kind IN ('CANCELLED','RESCHEDULED')), reason, old_starts_at, new_starts_at NULL,
                    made_by, created_at, done_at NULL)     -- NULL: còn vé, tiền hoặc thư chưa xử lý
                    -- UNIQUE (performance_id) WHERE kind = 'CANCELLED'
refund_window      (performance_id PK, closes_at, fee_percent INT CHECK (fee_percent BETWEEN 0 AND 100))
ticket_return      (ticket_id UUID PK, user_id, performance_id, hold_id, seat_id NULL, ga_inventory_id NULL, amount, fee, currency, created_at,
                    restocked_at NULL)                     -- NULL: tiền đã ghi lệnh hoàn, vé chưa về kho
```

Không có index `orders(performance_id)`: job huỷ quét cả bảng, để mỗi đơn mới không phải trả thêm một lần ghi index.

## 8. Invariant → ràng buộc / câu kiểm tra

| # | Invariant | Chặn bằng constraint | Kiểm tra sau load test (`scripts/check-invariants.sql`) |
|---|---|---|---|
| 1a | GA không oversell | `CHECK (available >= 0)` (từ v2) | `total = available + Σ hold_item.quantity (hold ACTIVE/CONVERTED)` và `available >= 0` |
| 1b | Ghế không thuộc 2 đơn | PK `seat_inventory` + partial unique `ticket` | Ghế SOLD có đúng 1 `order_item` trong đơn PAID |
| 2 | Giới hạn/user, không trùng đơn | `user_purchase` + `UNIQUE(user_id, idempotency_key)` | `user_purchase.quantity = Σ hold_item.quantity (hold ACTIVE/CONVERTED)` và `<= per_user_limit` |
| 2b | Vé đã bán ↔ đơn đã trả tiền | CAS hold `ACTIVE → CONVERTED` cùng lúc đơn → `PAID` (ADR-0010) | hold `CONVERTED` khi và chỉ khi có đơn `PAID`/`TICKET_ISSUED`/`REFUNDED` |
| 3 | Hết hạn trả kho | sweeper + Redis TTL | Không còn hold ACTIVE có `expires_at < now() - grace` |
| 4 | Không thanh toán 2 lần | partial unique `payment(order_id) WHERE SUCCEEDED` | Đếm payment SUCCEEDED theo order > 1 |
| 6 | Mỗi vé đã mua có đúng một mã QR còn hiệu lực | `UNIQUE(order_item_id, serial)` trừ vé `REISSUED` | `/api/admin/invariants`: `ticketMismatches` |
| 7 | Voucher không dùng quá số lượt | `CHECK (remaining >= 0)`, partial unique theo user | `voucherMismatches`: `total - remaining` = số đơn còn sống dùng mã |
| 8 | Vé bán lại: một tin một người mua, một lần đổi chủ, một khoản thu, một khoản trả | partial unique `resale_order(listing_id)`, `ticket.replaces UNIQUE` | `resaleMismatches` |
| 9 | Mỗi vé bán đúng giá thấp nhất trong 60 giây trước lúc giữ | PK `price_change`, giá mới chỉ có hiệu lực ở tương lai | `priceMismatches` |
| 10 | Hoàn đúng một lần; suất diễn huỷ xong thì không giữ đồng nào | `refund.id`, `returned_ticket.ticket_id` là PK; `CHECK (refund_requested <= amount)` | `changeMismatches` |
| 5 | Redis = DB | — | Job đối soát (P2 v3) |
