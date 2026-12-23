-- Tạo sẵn :orders đơn đã trả tiền, mỗi đơn 4 vé đứng, cho suất diễn :perf (kho phải còn đủ vé). Chỉ dùng cho load test với v2b.
-- Ghi cả hold, quota và payment để GET /api/admin/invariants/:perf vẫn phải đúng.
BEGIN;
CREATE TEMP TABLE seed ON COMMIT DROP AS
SELECT gen_random_uuid() AS order_id, gen_random_uuid() AS hold_id, 500000000 + n AS user_id, g.id AS ga, g.price_zone_id AS zone,
       (SELECT id FROM sale_phase WHERE performance_id = :perf LIMIT 1) AS phase
FROM generate_series(1, :orders) n, ga_inventory g WHERE g.performance_id = :perf;
INSERT INTO hold (id, performance_id, user_id, sale_phase_id, status, idempotency_key, expires_at, order_id)
SELECT hold_id, :perf, user_id, phase, 'CONVERTED', hold_id, now() + interval '10 minutes', order_id FROM seed;
INSERT INTO hold_item (hold_id, ga_inventory_id, quantity) SELECT hold_id, ga, 4 FROM seed;
INSERT INTO user_purchase (user_id, sale_phase_id, quantity, per_user_limit) SELECT user_id, phase, 4, 4 FROM seed;
UPDATE ga_inventory SET available = available - 4 * :orders WHERE performance_id = :perf;
INSERT INTO payment (id, order_id, provider, provider_txn_id, amount, status) SELECT gen_random_uuid(), order_id, 'mock', 'seed-' || order_id, 6000000, 'SUCCEEDED' FROM seed;
INSERT INTO orders (id, user_id, performance_id, sale_phase_id, hold_id, status, total_amount, idempotency_key, expires_at, paid_at)
SELECT order_id, user_id, :perf, phase, hold_id, 'PAID', 6000000, order_id, now() + interval '10 minutes', now() FROM seed;
INSERT INTO order_item (order_id, ga_inventory_id, price_zone_id, unit_price, quantity) SELECT order_id, ga, zone, 1500000, 4 FROM seed;
COMMIT;
