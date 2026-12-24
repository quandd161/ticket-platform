-- Tạo sẵn :orders đơn đã phát vé, mỗi đơn 2 vé đứng, cho suất diễn :perf (kho phải còn đủ vé), kèm giao dịch ở cổng giả lập. Chỉ dùng cho load test với v2b.
-- Ghi đủ hold, quota, payment, vé để GET /api/admin/invariants/:perf vẫn phải đúng. Mã QR là giả: các vé này không quét được.
BEGIN;
CREATE TEMP TABLE seed ON COMMIT DROP AS
SELECT uuidv7() AS order_id, gen_random_uuid() AS hold_id, uuidv7() AS payment_id, 600000000 + n AS user_id, g.id AS ga, g.price_zone_id AS zone,
       (SELECT id FROM sale_phase WHERE performance_id = :perf LIMIT 1) AS phase
FROM generate_series(1, :orders) n, ga_inventory g WHERE g.performance_id = :perf;
INSERT INTO hold (id, performance_id, user_id, sale_phase_id, status, idempotency_key, expires_at, order_id)
SELECT hold_id, :perf, user_id, phase, 'CONVERTED', hold_id, now() + interval '10 minutes', order_id FROM seed;
INSERT INTO hold_item (hold_id, ga_inventory_id, quantity) SELECT hold_id, ga, 2 FROM seed;
INSERT INTO user_purchase (user_id, sale_phase_id, quantity, per_user_limit) SELECT user_id, phase, 2, 4 FROM seed;
UPDATE ga_inventory SET available = available - 2 * :orders WHERE performance_id = :perf;
INSERT INTO payment (id, order_id, provider, provider_txn_id, amount, status) SELECT payment_id, order_id, 'mock', 'seed-' || payment_id, 3000000, 'SUCCEEDED' FROM seed;
INSERT INTO mock_gateway_payment (txn_id, merchant_ref, amount, currency, status, expires_at) SELECT 'seed-' || payment_id, payment_id, 3000000, 'VND', 'SUCCEEDED', now() FROM seed;
INSERT INTO orders (id, user_id, performance_id, sale_phase_id, hold_id, status, total_amount, idempotency_key, expires_at, paid_at)
SELECT order_id, user_id, :perf, phase, hold_id, 'TICKET_ISSUED', 3000000, order_id, now() + interval '10 minutes', now() FROM seed;
INSERT INTO order_item (order_id, ga_inventory_id, price_zone_id, unit_price, quantity) SELECT order_id, ga, zone, 1500000, 2 FROM seed;
INSERT INTO ticket (id, order_id, order_item_id, serial, user_id, performance_id, price_zone_id, qr)
SELECT uuidv7(), s.order_id, i.id, n, s.user_id, :perf, s.zone, repeat('x', 200) FROM seed s JOIN order_item i ON i.order_id = s.order_id, generate_series(1, 2) n;
COMMIT;
VACUUM ANALYZE orders, payment, ticket, mock_gateway_payment, order_item, hold, hold_item;
