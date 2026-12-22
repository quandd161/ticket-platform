-- Kiểm tra invariant sau load test (HANDOFF §6). Chạy:
--   docker compose exec -T postgres psql -U ticketing -d ticketing -v perf=<performanceId> -f - < scripts/check-invariants.sql
-- Mỗi truy vấn trả về 0 dòng = OK. Có dòng = vi phạm.

\echo '--- #1a GA: total == available + held + sold, available >= 0 (available = dòng chính + các bucket v2c)'
SELECT g.id AS ga_inventory_id, g.total, g.available, bk.available AS bucket_available,
       coalesce(sum(hi.quantity) FILTER (WHERE h.status = 'ACTIVE'), 0)    AS held,
       coalesce(sum(hi.quantity) FILTER (WHERE h.status = 'CONVERTED'), 0) AS sold,
       coalesce(sum(hi.quantity) FILTER (WHERE h.status IN ('ACTIVE', 'CONVERTED')), 0) - g.total AS oversold
FROM ga_inventory g
CROSS JOIN LATERAL (SELECT coalesce(sum(b.available), 0) AS available, coalesce(min(b.available), 0) AS min_available
                    FROM ga_inventory_bucket b WHERE b.ga_inventory_id = g.id) bk
LEFT JOIN hold_item hi ON hi.ga_inventory_id = g.id
LEFT JOIN hold h ON h.id = hi.hold_id
WHERE g.performance_id = :perf
GROUP BY g.id, bk.available, bk.min_available
HAVING g.available < 0 OR bk.min_available < 0
    OR g.total <> g.available + bk.available
                + coalesce(sum(hi.quantity) FILTER (WHERE h.status IN ('ACTIVE', 'CONVERTED')), 0);

\echo '--- #1b Ghế: HELD ↔ đúng một hold ACTIVE, SOLD ↔ đúng một hold CONVERTED của cùng đơn'
SELECT coalesce(a.seat_id, e.seat_id) AS seat_id, a.status AS seat_status, a.hold_id, a.order_id,
       e.status AS hold_status, e.hold_id AS expected_hold, e.order_id AS expected_order
FROM (SELECT * FROM seat_inventory WHERE performance_id = :perf AND status IN ('HELD', 'SOLD')) a
FULL JOIN (SELECT hi.seat_id, h.id AS hold_id, h.order_id, h.status
           FROM hold h JOIN hold_item hi ON hi.hold_id = h.id
           WHERE h.performance_id = :perf AND h.status IN ('ACTIVE', 'CONVERTED') AND hi.seat_id IS NOT NULL) e
     ON e.seat_id = a.seat_id
    AND ((a.status = 'HELD' AND e.status = 'ACTIVE' AND a.hold_id = e.hold_id)
         OR (a.status = 'SOLD' AND e.status = 'CONVERTED' AND a.order_id = e.order_id))
WHERE a.seat_id IS NULL OR e.seat_id IS NULL;

\echo '--- #2 Giới hạn/user: bộ đếm user_purchase khớp với hold và không vượt per_user_limit'
WITH held AS (
    SELECT h.user_id, h.sale_phase_id, sum(hi.quantity) AS quantity
    FROM hold h JOIN hold_item hi ON hi.hold_id = h.id
    WHERE h.performance_id = :perf AND h.status IN ('ACTIVE', 'CONVERTED') AND h.sale_phase_id IS NOT NULL
    GROUP BY h.user_id, h.sale_phase_id),
counted AS (
    SELECT up.user_id, up.sale_phase_id, up.quantity, sp.per_user_limit
    FROM user_purchase up JOIN sale_phase sp ON sp.id = up.sale_phase_id
    WHERE sp.performance_id = :perf)
SELECT user_id, sale_phase_id, c.quantity AS counted, held.quantity AS held, c.per_user_limit
FROM counted c FULL JOIN held USING (user_id, sale_phase_id)
WHERE coalesce(c.quantity, 0) <> coalesce(held.quantity, 0) OR c.quantity > c.per_user_limit;

\echo '--- #3 Hold quá hạn > 30s vẫn ACTIVE (sweeper chậm/hỏng)'
SELECT id, user_id, expires_at FROM hold
WHERE performance_id = :perf AND status = 'ACTIVE' AND expires_at < now() - interval '30 seconds';

\echo '--- Đơn ↔ vé: hold CONVERTED khi và chỉ khi có đơn đã trả tiền'
SELECT h.id AS hold_id, h.status AS hold_status, o.id AS order_id, o.status AS order_status
FROM hold h LEFT JOIN orders o ON o.hold_id = h.id
WHERE h.performance_id = :perf
  AND (h.status = 'CONVERTED') <> (coalesce(o.status, '') IN ('PAID', 'TICKET_ISSUED'))
UNION ALL
SELECT o.hold_id, NULL, o.id, o.status FROM orders o
WHERE o.performance_id = :perf AND o.status IN ('PAID', 'TICKET_ISSUED')
  AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.id = o.hold_id);

\echo '--- #4 Đơn có > 1 payment SUCCEEDED (partial unique index đã chặn; kiểm tra phòng hờ)'
SELECT p.order_id, count(*) FROM payment p JOIN orders o ON o.id = p.order_id
WHERE o.performance_id = :perf AND p.status = 'SUCCEEDED'
GROUP BY p.order_id HAVING count(*) > 1;

\echo '--- Đơn ↔ tiền: đơn PAID có đúng một payment SUCCEEDED, và ngược lại'
SELECT o.id AS order_id, o.status, count(p.id) AS succeeded_payments
FROM orders o LEFT JOIN payment p ON p.order_id = o.id AND p.status = 'SUCCEEDED'
WHERE o.performance_id = :perf
GROUP BY o.id, o.status
HAVING count(p.id) <> CASE WHEN o.status IN ('PAID', 'TICKET_ISSUED') THEN 1 ELSE 0 END;

\echo '--- Tiền ở cổng giả lập khớp với payment (chờ webhook, đối soát và hoàn tiền xong rồi hãy chạy)'
SELECT p.id AS payment_id, p.status, g.status AS gateway_status
FROM payment p JOIN orders o ON o.id = p.order_id JOIN mock_gateway_payment g ON g.merchant_ref = p.id
WHERE o.performance_id = :perf
  AND (p.status, g.status) NOT IN (('SUCCEEDED', 'SUCCEEDED'), ('FAILED', 'FAILED'), ('FAILED', 'PENDING'),
                                   ('INITIATED', 'PENDING'), ('REFUNDED', 'REFUNDED'));
