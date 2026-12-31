# 01 — Data model

> Trạng thái: khớp với schema ở migration **V20** (đối chiếu 2026-12-30). Lý do của từng thay đổi nằm trong ADR; nguồn chính xác nhất là `src/main/resources/db/`.
> DB: PostgreSQL 18, extension `btree_gist` (chặn đợt bán chồng giờ) và `pg_stat_statements` (đo). Tiền lưu `BIGINT` theo đơn vị nhỏ nhất (VND → đồng), không dùng float.
> Thời gian lưu `TIMESTAMPTZ`, luôn lấy từ server/DB (`now()`), không tin client.

> **ID nói nó thuộc cụm nào khi chạy nhiều vùng (ADR-0024).** Số: `cụm × 10^12 + n`. UUID: version 8, hai chữ số hex sau version là số cụm (`xxxxxxxx-xxxx-8CCx-…`).
> Chỉ có một vùng thì vẫn là sequence bình thường và UUIDv7. Bảng không có thêm cột nào; V17 chỉ thêm `mock_gateway_payment.notify_url`.

> Trong các khối SQL, cột không ghi `NULL` thường là `NOT NULL`; cột nào quan trọng mà cho phép trống thì có ghi rõ.

## 1. Tổng quan theo module

Nét liền là foreign key thật. Nét đứt là chỉ lưu id, DB không kiểm tra (khác module, hoặc bảng nóng).

**Bán vé:**

```mermaid
erDiagram
    VENUE ||--o{ SECTION : has
    SECTION ||--o{ SEAT : has
    EVENT ||--o{ PERFORMANCE : has
    VENUE ||--o{ PERFORMANCE : hosts
    PERFORMANCE ||--o{ PRICE_ZONE : defines
    PRICE_ZONE ||--o{ PRICE_CHANGE : "lịch sử giá"
    PRICE_ZONE ||--o| PRICING_RULE : "giá động"
    PERFORMANCE ||--o{ SALE_PHASE : sells_in
    PERFORMANCE ||--o| WAITING_ROOM : "phòng chờ"
    PERFORMANCE ||..o| SALE_CLOSED : "đã huỷ"
    SALE_PHASE ||--o{ SALE_PHASE_ACCESS : "ai được mua"
    SALE_PHASE ||--o{ SALE_PHASE_REGISTRATION : "ai đăng ký"
    SALE_PHASE ||..o{ USER_PURCHASE : "quota mỗi user"
    PERFORMANCE ||..o{ SEAT_INVENTORY : "1 dòng / ghế"
    PERFORMANCE ||..o{ GA_INVENTORY : "1 dòng / khu đứng"
    PRICE_ZONE ||..o{ SEAT_INVENTORY : prices
    PRICE_ZONE ||..o{ GA_INVENTORY : prices
    GA_INVENTORY ||--o{ GA_INVENTORY_BUCKET : "chia kho (v2c)"
    HOLD ||--o{ HOLD_ITEM : contains
    HOLD |o..o{ SEAT_INVENTORY : "đang giữ"
    GA_INVENTORY |o..o{ HOLD_ITEM : "trừ từ"
    HOLD ||..o| ORDERS : checkout
    ORDERS ||--o{ ORDER_ITEM : contains
```

**Tiền, vé và sau khi bán:**

```mermaid
erDiagram
    ORDERS ||..o{ PAYMENT : "paid_by (kind = ORDER)"
    RESALE_ORDER ||..o{ PAYMENT : "paid_by (kind = RESALE)"
    PAYMENT ||--o{ REFUND : "hoàn từng phần"
    ORDERS ||..o| VOUCHER_REDEMPTION : "dùng mã"
    VOUCHER ||..o{ VOUCHER_REDEMPTION : "lượt dùng"
    ORDERS ||..o{ TICKET : "phát vé"
    ORDER_ITEM ||..o{ TICKET : issues
    TICKET |o..o| TICKET : "replaces (đổi chủ)"
    TICKET ||..o{ GATE_INCIDENT : "sự cố ở cổng"
    TICKET ||..o{ RESALE_LISTING : "đăng bán"
    RESALE_LISTING ||--o{ RESALE_ORDER : "người mua giữ"
    RESALE_ORDER ||--o| RESALE_PAYOUT : "trả người bán"
    TICKET ||..o| TICKET_RETURN : "trả vé"
    TICKET ||..o| RETURNED_TICKET : "đã về kho"
    PERFORMANCE ||..o{ PERFORMANCE_CHANGE : "huỷ, dời"
    PERFORMANCE ||..o| REFUND_WINDOW : "được trả vé tới khi nào"
```

Không vẽ, vì đứng riêng hoặc chỉ gắn với user và suất diễn: `user_account`, `notification`, `restock_watch`, `resale_quota`, `payment_webhook_event`, `statement_run`, `statement_line`,
`payment_issue`, `outbox_event`, `cdc_heartbeat` và các bảng giả lập (§7d).

| Module (package) | Bảng sở hữu | Ghi chú |
|---|---|---|
| `catalog` | `venue`, `section`, `seat`, `event`, `performance`, `price_zone`, `price_change` | Read-heavy, gần như bất biến sau khi publish; giá đổi bằng cách ghi thêm vào `price_change` |
| `pricing` | `pricing_rule` | Luật giá động (ADR-0023) |
| `identity` | `user_account`, `email_verification`, `password_reset` | Tài khoản; `user_id` ở module khác không có FK tới đây |
| `waitingroom` | `waiting_room` | Cấu hình; hàng đợi ở Redis (`wr:*`) |
| `campaign` | `sale_phase`, `sale_phase_access`, `sale_phase_registration`, `sale_closed` | Presale, Verified Fan (ADR-0013); suất đã huỷ (ADR-0026) |
| `inventory` ⭐ | `seat_inventory`, `ga_inventory`, `ga_inventory_bucket`, `hold`, `hold_item`, `user_purchase`, `returned_ticket` | Lõi contention |
| `order` | `orders`, `order_item` | State machine đơn |
| `payment` | `payment`, `payment_webhook_event`, `refund`, `statement_run`, `statement_line`, `payment_issue` | Webhook idempotent theo `provider_event_id`; hoàn tiền (ADR-0026), đối chiếu sao kê (ADR-0025) |
| `promotion` | `voucher`, `voucher_redemption` | Kho nóng thứ hai (ADR-0017) |
| `ticketing` | `ticket`, `gate_incident` | Vé QR, soát vé (ADR-0018) |
| `resale` | `resale_listing`, `resale_order`, `resale_quota`, `resale_payout` | Chợ bán lại (ADR-0022) |
| `changes` | `performance_change`, `refund_window`, `ticket_return` | Huỷ, dời suất diễn và trả vé (ADR-0026) |
| `notification` | `notification`, `restock_watch` | Hàng đợi gửi email (ADR-0019) |
| `remote` | `outbox_event` | Transactional outbox, chỉ khi chạy tách service (P5) |
| `dashboard` | không có | Đọc `orders`, `ticket` và catalog qua CDC, giữ tổng trong Kafka Streams (ADR-0020). Chỉ `cdc_heartbeat` là bảng của nó, do Debezium ghi |
| `audit`, `region`, `shared` | không có | `audit` chỉ đọc bảng của module khác để kiểm tra invariant |
| `payment.mockgateway`, `notification.mockmail` | `mock_gateway_*`, `mock_mail` | Đóng vai hệ thống bên ngoài (§7d); code khác không được đụng vào |

Chạy tách service (ADR-0016): DB `inventory` chứa bảng của `inventory`, DB `queue` chứa `waiting_room`, DB `core` chứa phần còn lại.

**Quy tắc ranh giới module:** module chỉ ghi vào bảng của mình. Đọc chéo qua API Java của
module khác (Spring Modulith kiểm tra). Không có foreign key chéo module trỏ vào bảng *nóng*
(`seat_inventory`, `ga_inventory`) để P5 tách service không phải gỡ FK — chỉ giữ FK trong
cùng module. FK chéo module tới bảng tĩnh của `catalog` thì được phép, hiện có ba cái: `sale_phase` và `waiting_room` → `performance`,
`pricing_rule` → `price_zone`. Riêng `waiting_room` ở DB `queue` không có FK, vì `performance` nằm ở DB `core`.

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
organizer    (id BIGINT IDENTITY PK, name TEXT, created_at)   -- V27: UNIQUE lower(name) (ADR-0031)
event        (id BIGSERIAL PK, name TEXT, description TEXT NULL, organizer TEXT,   -- organizer: tên người mua đọc
              organizer_id FK NULL,                         -- V27: ban quản lý, NULL = chỉ admin
              status TEXT CHECK (status IN ('DRAFT','PUBLISHED','CANCELLED')), created_at)
performance  (id BIGSERIAL PK, event_id FK, venue_id FK, starts_at TIMESTAMPTZ,
              status TEXT CHECK (status IN ('SCHEDULED','ON_SALE','SOLD_OUT','ENDED','CANCELLED')))
price_zone   (id BIGSERIAL PK, performance_id FK, code TEXT, name TEXT,
              price BIGINT CHECK (price >= 0), currency CHAR(3) DEFAULT 'VND',
              UNIQUE (performance_id, code))          -- price: giá gốc
price_change (price_zone_id FK, effective_at TIMESTAMPTZ, price BIGINT CHECK (price >= 0), reason TEXT, created_at,   -- V16
              PRIMARY KEY (price_zone_id, effective_at))
pricing_rule (price_zone_id PK FK, performance_id, capacity INT, min_price, max_price, max_step_percent INT, interval_seconds INT,   -- V16, module pricing
              sell_out_by TIMESTAMPTZ, last_run_at TIMESTAMPTZ, last_sold BIGINT,   -- last_*: mốc đo tốc độ bán
              CHECK (max_price >= min_price), CHECK (max_step_percent BETWEEN 1 AND 50))
```

- **Giá đang có hiệu lực** là dòng `price_change` mới nhất có `effective_at <= now`, không có dòng nào thì là giá gốc. Bảng chỉ ghi thêm và `effective_at` luôn ở
  tương lai lúc ghi, nên giá của một thời điểm đã qua không bao giờ đổi (ADR-0023).
- `CHECK` cho phép nhiều trạng thái hơn mức đang dùng: sự kiện tạo ra là `PUBLISHED` luôn, suất diễn tạo ra là `ON_SALE` và chỉ có thể thành `CANCELLED`.
  Chưa code nào đặt `DRAFT`, `SCHEDULED`, `SOLD_OUT`, `ENDED`.
- Layout ghế (`section`, `seat`) thuộc **venue**, dùng lại cho nhiều suất diễn.
- Giá thuộc **performance**: cùng ghế, suất khác có thể giá khác. Ghế → khu giá được gán
  trong `seat_inventory.price_zone_id`.

## 3. Campaign

```sql
sale_phase   (id BIGSERIAL PK, performance_id FK, kind TEXT CHECK (kind IN ('PRESALE','VERIFIED_FAN','GENERAL')),
              starts_at TIMESTAMPTZ, ends_at TIMESTAMPTZ,
              per_user_limit INT CHECK (per_user_limit > 0),
              access_code_hash TEXT NULL,                    -- PRESALE thì bắt buộc
              registration_ends_at NULL, winner_count INT NULL, lottery_seed BYTEA NULL, drawn_at NULL,   -- V8: VERIFIED_FAN
              earliest_end TIMESTAMPTZ NULL,                 -- V26: giờ đóng sớm nhất từng có từ lúc mở, NULL = chưa đổi (ADR-0009 mục 11)
              CHECK (ends_at > starts_at),
              CHECK (kind <> 'PRESALE' OR access_code_hash IS NOT NULL),
              CHECK (kind <> 'VERIFIED_FAN' OR (registration_ends_at < starts_at AND winner_count IS NOT NULL AND lottery_seed IS NOT NULL)),
              EXCLUDE USING gist (performance_id WITH =, tstzrange(starts_at, ends_at) WITH &&))
              -- V8: hai đợt bất kỳ của cùng suất không được chồng giờ, nên "đợt nào đang bán" luôn có tối đa một đáp án
              -- lottery_seed giữ kín tới lúc bốc thăm; sha256 của nó được công bố từ đầu
sale_closed  (performance_id PK, closed_at)               -- V19: suất diễn đã huỷ thì không còn đợt bán nào, kể cả đợt tạo sau
sale_phase_access(sale_phase_id, user_id, granted_at, PRIMARY KEY (sale_phase_id, user_id))   -- V8: ai được mua đợt không mở rộng
sale_phase_registration(sale_phase_id, user_id, device_id, registered_at, PRIMARY KEY (sale_phase_id, user_id))
user_purchase(user_id BIGINT, sale_phase_id BIGINT, quantity INT CHECK (quantity >= 0), per_user_limit INT,   -- V11: thuộc inventory, bỏ FK
              PRIMARY KEY (user_id, sale_phase_id))          -- bộ đếm cho invariant #2
```

`user_purchase.quantity` = tổng vé user đang giữ + đã mua trong đợt. Tăng khi tạo hold
(`UPDATE ... SET quantity = quantity + :n WHERE quantity + :n <= :limit`), giảm khi hold
hết hạn/huỷ. Một câu UPDATE có điều kiện → không cần lock riêng. Chi tiết và bản v3 (bộ đếm ở Redis): ADR-0009.
`per_user_limit` được chép từ `sale_phase`, để `inventory` không phải đọc bảng của `campaign`.

### 3b. Tài khoản và phòng chờ

```sql
user_account (id BIGINT IDENTITY PK,                         -- V10: bắt đầu từ 1 tỉ, để không trùng id tự chọn khi dev và load test
              email TEXT UNIQUE CHECK (email = lower(email)), password_hash TEXT,
              email_verified_at NULL,                        -- V22: chưa xác minh thì chưa lấy được vé
              role TEXT CHECK (role IN ('USER','ADMIN','ORGANIZER','GATE')), created_at,   -- V13: GATE = máy quét, chỉ gọi được /api/gate/**
              organizer_id FK NULL,                          -- V27: ORGANIZER phải có; GATE có thì chỉ quét vé của ban đó; USER, ADMIN không được có
              scanner_name TEXT NULL,                        -- V29: có tên = máy quét, email chỉ là tên đăng nhập (ADR-0033)
              session_generation INT, sessions_ended_at NULL,  -- V25: token có gen nhỏ hơn thì hết hiệu lực (ADR-0015 mục 7)
              locked_at NULL)                                -- V25
password_reset (user_id PK FK, code, sent_at, expires_at)    -- V25: mã đặt lại mật khẩu đang chờ
staff_invite (id PK, organizer_id FK, email, role, invited_by, created_at, expires_at, UNIQUE (organizer_id, email))   -- V29: lời mời chờ nhận
two_factor   (user_id PK FK, secret BYTEA NULL,              -- V28 (ADR-0032): khoá của ứng dụng xác thực, đã mã hoá; NULL = đang cài dở
              last_step BIGINT,                              -- mỗi mã dùng một lần: chỉ nhận bước lớn hơn
              pending_secret NULL, pending_until NULL,       -- khoá mới chờ xác nhận
              attempts INT, attempts_since)                  -- 5 lần sai mỗi 15 phút
recovery_code (user_id FK two_factor, hash BYTEA, PK (user_id, hash))   -- V28: dùng xong thì xoá
email_verification (user_id PK FK, code TEXT, attempts INT, sent_at, expires_at)   -- V22: mã đang chờ, mỗi tài khoản một mã
waiting_room (performance_id PK FK, opens_at TIMESTAMPTZ,    -- V9. Có dòng ở đây thì phải qua phòng chờ mới giữ được vé
              admit_per_second INT,                          -- tốc độ cho vào của cả hệ thống, không phải của từng instance
              max_active INT,                                -- số người có pass còn hạn cùng lúc
              pass_ttl_seconds INT)                          -- cả ba số đều phải > 0
```

## 4. Inventory ⭐

```sql
seat_inventory (performance_id BIGINT, seat_id BIGINT, price_zone_id BIGINT,
                section_id BIGINT, row_no INT, seat_number INT,   -- V7: chép từ catalog, để tìm ghế liền nhau
                status TEXT CHECK (status IN ('AVAILABLE','HELD','SOLD','BLOCKED')),   -- BLOCKED: chưa code nào đặt
                hold_id UUID NULL, order_id UUID NULL,
                version INT NOT NULL DEFAULT 0,
                updated_at TIMESTAMPTZ,
                PRIMARY KEY (performance_id, seat_id),
                CHECK ((status = 'HELD') = (hold_id IS NOT NULL)))

ga_inventory   (id BIGSERIAL PK, performance_id BIGINT, section_id BIGINT, price_zone_id BIGINT,
                total INT CHECK (total >= 0),
                available INT CHECK (available >= 0),   -- CHECK có từ V2; V1 cố ý bỏ để tái hiện oversell
                version INT NOT NULL DEFAULT 0,
                UNIQUE (performance_id, section_id))

ga_inventory_bucket (ga_inventory_id BIGINT FK, bucket_no SMALLINT, -- P2 v2c (V3 migration)
                available INT CHECK (available >= 0),
                PRIMARY KEY (ga_inventory_id, bucket_no))
                -- vé còn = ga_inventory.available + sum(bucket.available); kho bucket thì dòng chính = 0

hold           (id UUID PK, performance_id BIGINT, user_id BIGINT, sale_phase_id BIGINT NULL,
                status TEXT CHECK (status IN ('ACTIVE','CONVERTED','EXPIRED','RELEASED')),
                idempotency_key TEXT, expires_at TIMESTAMPTZ, created_at, updated_at,
                order_id UUID NULL,              -- V5: đơn đã checkout hold này; khác NULL → phải huỷ qua đơn
                UNIQUE (user_id, idempotency_key))
                -- INDEX (expires_at) WHERE status = 'ACTIVE'  → sweeper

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
  cùng ghi). Đây là chỗ P2 trình diễn v0 → v3; từ V2 có thêm `CHECK (available >= 0)`.
  v2c chia counter thành N dòng `ga_inventory_bucket` (ADR-0007).
- UUID cho `hold`/`orders` vì client/worker có thể sinh trước (idempotent, P2 v3 khi ghi
  DB bất đồng bộ). Dùng UUIDv7 (có thứ tự thời gian) để tránh phân mảnh B-tree.

## 5. Order

```sql
orders     (id UUID PK, user_id BIGINT, performance_id BIGINT, sale_phase_id BIGINT NULL,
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

Đơn mới tạo ra đã là `RESERVED`; `PENDING` có trong `CHECK` nhưng chưa code nào ghi. Sơ đồ trạng thái: ADR-0010.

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
                       -- partial unique: một đơn chỉ có một payment RECEIVED hoặc SUCCEEDED (invariant #4; RECEIVED từ V12)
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
                -- kind: UNKNOWN | MISSING_AT_GATEWAY | AMOUNT_MISMATCH | REFUND_NOT_DONE | REFUNDED_BUT_KEPT | SENT_BUT_WITHHELD
```

`payment.id` bắt đầu bằng giờ tạo, nên lọc payment theo thời gian dùng khoá chính (`Ids.firstAt`), không cần index theo `created_at`.

## 7. Sau khi bán (P6, V13) & Outbox

```sql
voucher            (id BIGINT PK, code TEXT UNIQUE, performance_id NULL, percent_off | amount_off, max_discount, min_order_amount,
                    starts_at, ends_at, total INT, remaining INT CHECK (remaining BETWEEN 0 AND total),
                    CHECK ((percent_off IS NULL) <> (amount_off IS NULL)))   -- performance_id NULL = dùng cho mọi suất diễn
voucher_redemption (order_id UUID PK, voucher_id, user_id, discount, redeemed_at, released_at NULL)   -- không FK tới voucher (ADR-0017)
                    -- UNIQUE (voucher_id, user_id) WHERE released_at IS NULL
ticket       (id UUID PK, order_id, order_item_id, serial INT, user_id, performance_id, price_zone_id, seat_id NULL,
              qr TEXT, status TEXT CHECK (status IN ('ISSUED','CHECKED_IN','VOID','REISSUED')), issued_at,
              replaces UUID NULL UNIQUE,         -- V15: vé mới sau khi đổi chủ trỏ về vé cũ (REISSUED)
              paid_as UUID NULL, gift_from BIGINT NULL,   -- V21: vé lúc được trả tiền, và người đã trả (vé được tặng). NULL = vé mua
              scan_id UUID NULL, checked_in_at NULL, checked_in_by NULL,
              closed_in XID8 NULL,               -- V30: transaction đưa vé ra khỏi ISSUED, trigger ghi. Máy quét hỏi phần mới theo cột này
              CHECK ((status = 'CHECKED_IN') = (scan_id IS NOT NULL)))
              -- UNIQUE (order_item_id, serial) WHERE status <> 'REISSUED'
              -- UNIQUE (performance_id, seat_id) WHERE status NOT IN ('VOID','REISSUED') AND seat_id IS NOT NULL
gate_incident (scan_id UUID PK, ticket_id, performance_id, device, reason TEXT CHECK (reason IN ('ALREADY_USED','REVOKED')), scanned_at, recorded_at)
              -- máy quét offline đã cho vào, tới lúc đồng bộ mới biết vé đã dùng hoặc đã bị thu hồi
notification  (id UUID PK, user_id, priority SMALLINT, dedup_key TEXT UNIQUE, subject, body,
               status TEXT CHECK (status IN ('PENDING','SENT','FAILED','EXPIRED')), send_at, expires_at NULL, attempts, last_error NULL,
               created_at, sent_at NULL)
restock_watch (performance_id, user_id, created_at, PRIMARY KEY (performance_id, user_id))
outbox_event (id UUID PK, aggregate_type TEXT, aggregate_id TEXT, event_type TEXT,
              payload JSONB, created_at TIMESTAMPTZ, traceparent TEXT NULL)   -- gửi xong thì xoá
cdc_heartbeat (id INT PK CHECK (id = 1), at TIMESTAMPTZ)   -- V14: một dòng, Debezium cập nhật mỗi 5 giây để slot nhả WAL cả khi DB này yên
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
                UNIQUE (buyer_id, idempotency_key),
                CHECK ((status IN ('PAID','REFUNDED')) = (new_ticket_id IS NOT NULL)))
                -- UNIQUE (listing_id) WHERE status IN ('RESERVED','PAYING','PAID')
resale_quota   (user_id, performance_id, quantity INT CHECK (quantity >= 0), PRIMARY KEY (user_id, performance_id))
resale_payout  (order_id UUID PK FK, seller_id, amount, currency, status TEXT CHECK (status IN ('PENDING','WITHHELD','APPROVED','PAID','CANCELLED')), due_at, updated_at)
                -- WITHHELD: mã cũ của người bán đã được dùng ở cổng, chờ ban tổ chức xem. CANCELLED: suất diễn bị huỷ
```

## 7b'. Tặng vé (V21, ADR-0028)

```sql
ticket_transfer (id UUID PK, ticket_id, performance_id, from_user, to_user, status TEXT CHECK (status IN ('PENDING','ACCEPTED','DECLINED','WITHDRAWN')),
                 new_ticket_id UUID NULL UNIQUE, created_at, updated_at,
                 CHECK ((status = 'ACCEPTED') = (new_ticket_id IS NOT NULL)))
                 -- UNIQUE (ticket_id) WHERE status = 'PENDING'
```

## 7c. Huỷ, dời suất diễn và trả vé (V19, ADR-0026)

```sql
performance_change (id BIGINT PK, performance_id, kind TEXT CHECK (kind IN ('CANCELLED','RESCHEDULED')), reason, old_starts_at, new_starts_at NULL,
                    made_by, created_at, done_at NULL)     -- NULL: còn vé, tiền hoặc thư chưa xử lý
                    -- CHECK ((kind = 'RESCHEDULED') = (new_starts_at IS NOT NULL))
                    -- UNIQUE (performance_id) WHERE kind = 'CANCELLED'
refund_window      (performance_id PK, closes_at, fee_percent INT CHECK (fee_percent BETWEEN 0 AND 100))
ticket_return      (ticket_id UUID PK, user_id, performance_id, hold_id, seat_id NULL, ga_inventory_id NULL, amount, fee, currency, created_at,
                    restocked_at NULL)                     -- NULL: tiền đã ghi lệnh hoàn, vé chưa về kho
                    -- CHECK ((seat_id IS NULL) <> (ga_inventory_id IS NULL)); amount = 0 là vé miễn phí, không có dòng refund
```

Không có index `orders(performance_id)`: job huỷ quét cả bảng, để mỗi đơn mới không phải trả thêm một lần ghi index.

## 7d. Bảng của hệ thống giả lập

Đóng vai cổng thanh toán và nhà cung cấp email. Lưu ở DB thay vì RAM để app chết giữa chừng thì "ngân hàng" vẫn nhớ ai đã trả tiền.

```sql
mock_gateway_payment (txn_id TEXT PK, merchant_ref UUID UNIQUE,   -- merchant_ref = payment.id
                      amount, currency, status TEXT CHECK (status IN ('PENDING','SUCCEEDED','FAILED','REFUNDED')),   -- REFUNDED = đã hoàn hết
                      refunded_amount BIGINT CHECK (refunded_amount BETWEEN 0 AND amount),   -- V19
                      expires_at, created_at, notify_url TEXT NULL)   -- V17: gửi webhook về đâu; NULL = chính app này
mock_gateway_refund  (refund_ref UUID PK, merchant_ref UUID, amount, created_at)               -- V19
mock_gateway_payout  (merchant_ref UUID PK, user_id, amount, currency, created_at)             -- V15: merchant_ref = resale_order.id
mock_mail            (message_id UUID PK, recipient, subject, body, received_at)               -- V13: message_id = notification.id
```

## 8. Invariant → ràng buộc / câu kiểm tra

| # | Invariant | Chặn bằng constraint | Kiểm tra sau load test (`scripts/check-invariants.sql`) |
|---|---|---|---|
| 1a | GA không oversell | `CHECK (available >= 0)` (từ v2) | `total = available + Σ hold_item.quantity (hold ACTIVE/CONVERTED)` và `available >= 0` |
| 1b | Ghế không thuộc 2 đơn | PK `seat_inventory` + partial unique `ticket` | Ghế SOLD có đúng 1 `order_item` trong đơn PAID |
| 2 | Giới hạn/user, không trùng đơn | `user_purchase` + `UNIQUE(user_id, idempotency_key)` | `user_purchase.quantity = Σ hold_item.quantity (hold ACTIVE/CONVERTED)` và `<= per_user_limit` |
| 2b | Vé đã bán ↔ đơn đã trả tiền | CAS hold `ACTIVE → CONVERTED` cùng lúc đơn → `PAID` (ADR-0010) | hold `CONVERTED` khi và chỉ khi có đơn `PAID`/`TICKET_ISSUED`/`REFUNDED` |
| 3 | Hết hạn trả kho | sweeper + Redis TTL | Không còn hold ACTIVE có `expires_at < now() - grace` |
| 4 | Không thanh toán 2 lần | partial unique `payment(order_id) WHERE status IN ('RECEIVED','SUCCEEDED')` | `scripts/check-invariants-payment.sql`: không đơn nào có > 1 payment `RECEIVED`/`SUCCEEDED` |
| 6 | Mỗi vé đã mua có đúng một mã QR còn hiệu lực | `UNIQUE(order_item_id, serial)` trừ vé `REISSUED` | `/api/admin/invariants`: `ticketMismatches` |
| 7 | Voucher không dùng quá số lượt | `CHECK (remaining >= 0)`, partial unique theo user | `voucherMismatches`: `total - remaining` = số đơn còn sống dùng mã |
| 8 | Vé bán lại: một tin một người mua, một lần đổi chủ, một khoản thu, một khoản trả | partial unique `resale_order(listing_id)`, `ticket.replaces UNIQUE` | `resaleMismatches` |
| 9 | Mỗi vé bán đúng giá thấp nhất trong 60 giây trước lúc giữ | PK `price_change`, giá mới chỉ có hiệu lực ở tương lai | `priceMismatches` |
| 10 | Hoàn đúng một lần; suất diễn huỷ xong thì không giữ đồng nào | `refund.id`, `returned_ticket.ticket_id` là PK; `CHECK (refund_requested <= amount)` | `changeMismatches` |
| 5 | Redis = DB | — | Job đối soát (P2 v3) |

## 9. Index

Ngoài index của primary key và `UNIQUE` đã ghi ở từng bảng. Phần lớn là partial index: job chỉ tìm việc chưa xong, nên index nhỏ và dòng đã xong tự rời khỏi index.

**Unique có điều kiện** (là ràng buộc, không phải để chạy nhanh):

| Index | Trên | Bảo đảm |
|---|---|---|
| `payment_one_open_per_order` | `payment (order_id) WHERE status = 'INITIATED'` | Bấm thanh toán hai lần không ra hai giao dịch |
| `payment_one_success_per_order` | `payment (order_id) WHERE status IN ('RECEIVED','SUCCEEDED')` | Một đơn nhận tiền một lần |
| `voucher_once_per_user` | `voucher_redemption (voucher_id, user_id) WHERE released_at IS NULL` | Mỗi người dùng một mã một lần |
| `ticket_one_per_place` | `ticket (order_item_id, serial) WHERE status <> 'REISSUED'` | Phát vé lặp lại không ra vé thừa |
| `ticket_one_per_seat` | `ticket (performance_id, seat_id) WHERE status NOT IN ('VOID','REISSUED') AND seat_id IS NOT NULL` | Một ghế một vé còn sống |
| `resale_one_listing_per_ticket` | `resale_listing (ticket_id) WHERE status <> 'CANCELLED'` | Một vé một tin đăng |
| `resale_one_buyer_per_listing` | `resale_order (listing_id) WHERE status IN ('RESERVED','PAYING','PAID')` | Một tin một người mua |
| `performance_cancelled_once` | `performance_change (performance_id) WHERE kind = 'CANCELLED'` | Suất diễn huỷ một lần |
| `statement_run_one_at_a_time` | `statement_run ((true)) WHERE status = 'RUNNING'` | Mỗi lúc một lần đối chiếu |

**Cho job và truy vấn:**

| Index | Trên | Dùng cho |
|---|---|---|
| `hold_active_expiry_idx` | `hold (expires_at) WHERE status = 'ACTIVE'` | Sweeper thu hồi hold quá hạn |
| `hold_performance_id_status_idx` | `hold (performance_id, status)` | Kiểm tra invariant theo suất diễn |
| `hold_item_hold_id_idx` | `hold_item (hold_id)` | Lấy các dòng của một hold |
| `hold_item_ga_inventory_id_idx` | `hold_item (ga_inventory_id) WHERE ga_inventory_id IS NOT NULL` | Kiểm tra invariant theo kho vé đứng |
| `seat_inventory_hold_id_idx` | `seat_inventory (hold_id) WHERE hold_id IS NOT NULL` | Bán hoặc trả các ghế của một hold |
| `orders_status_expires_at_idx` | `orders (status, expires_at)` | Job hết hạn đơn, job phát vé, đơn kẹt ở `CONFIRMING` |
| `order_item_order_id_idx` | `order_item (order_id)` | Lấy các dòng của một đơn |
| `payment_order_idx` | `payment (order_id)` | Payment của một đơn |
| `payment_unfinished_idx` | `payment (status, created_at) WHERE status IN ('INITIATED','REFUND_PENDING')` | Job đối soát và job hoàn tiền |
| `refund_payment_idx` | `refund (payment_id)` | Các lần hoàn của một payment |
| `refund_pending_idx` | `refund (created_at, id) WHERE status = 'PENDING'` | Job gửi lệnh hoàn |
| `payment_issue_open_idx` | `payment_issue (found_at, reference) WHERE resolved_at IS NULL` | Danh sách khoản lệch chờ duyệt |
| `ticket_order_idx` | `ticket (order_id)` | Vé của một đơn |
| `ticket_dead_idx` | `ticket (performance_id) WHERE status IN ('VOID','REISSUED')` | Danh sách mã đã chết cho máy quét |
| `gate_incident_performance_idx`, `gate_incident_ticket_idx` | `gate_incident (performance_id)`, `(ticket_id)` | Báo cáo sự cố; có giữ tiền của người bán lại không |
| `notification_due_idx` | `notification (priority, send_at) WHERE status = 'PENDING'` | Lấy thư tới giờ gửi |
| `restock_watch_queue_idx` | `restock_watch (performance_id, created_at)` | Báo có vé lại theo thứ tự đăng ký |
| `resale_market_idx` | `resale_listing (performance_id, price_zone_id, price, id) WHERE status = 'ACTIVE'` | Xem chợ, lấy vé rẻ nhất |
| `resale_listing_seller_idx` | `resale_listing (seller_id)` | Tin đăng của một người |
| `resale_order_open_idx` | `resale_order (expires_at) WHERE status IN ('RESERVED','PAYING')` | Job hết hạn đơn mua lại |
| `resale_payout_unpaid_idx` | `resale_payout (due_at) WHERE status IN ('PENDING','APPROVED')` | Job trả tiền người bán |
| `resale_payout_paid_idx` | `resale_payout (updated_at) WHERE status = 'PAID'` | Đối chiếu sao kê, phần chuyển ra |
| `performance_change_open_idx` | `performance_change (id) WHERE done_at IS NULL` | Job xử lý huỷ, dời |
| `performance_change_performance_idx` | `performance_change (performance_id)` | Các lần thay đổi của một suất diễn |
| `ticket_return_not_restocked_idx` | `ticket_return (created_at) WHERE restocked_at IS NULL` | Job đưa vé về kho |
| `performance_event_id_idx`, `sale_phase_performance_id_idx` | `performance (event_id)`, `sale_phase (performance_id)` | Suất của một sự kiện, đợt bán của một suất |
| `mock_gateway_payment_statement_idx`, `mock_gateway_payout_statement_idx` | `(created_at, merchant_ref)` | Cổng giả lập liệt kê sao kê |
| `mock_mail_recipient_idx` | `mock_mail (recipient)` | Đọc hộp thư giả lập |

Cố ý không có: `orders (performance_id)` (§7c) và `payment (created_at)` (§6).
