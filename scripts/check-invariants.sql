-- Kiểm tra invariant sau load test (HANDOFF §6). Chạy:
--   cat scripts/check-invariants.sql scripts/check-invariants-payment.sql \
--     | docker compose exec -T postgres psql -U ticketing -d ticketing -v perf=<performanceId> -f -
-- Chạy tách service thì kho và đơn ở hai DB: phần trong file này thay bằng GET /api/admin/invariants/<performanceId>, phần tiền
-- (check-invariants-payment.sql) chạy trên DB core.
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
           WHERE h.performance_id = :perf AND h.status IN ('ACTIVE', 'CONVERTED') AND hi.seat_id IS NOT NULL AND hi.quantity > 0) e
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
    SELECT up.user_id, up.sale_phase_id, up.quantity, up.per_user_limit
    FROM user_purchase up JOIN sale_phase sp ON sp.id = up.sale_phase_id
    WHERE sp.performance_id = :perf)
SELECT user_id, sale_phase_id, c.quantity AS counted, held.quantity AS held, c.per_user_limit
FROM counted c FULL JOIN held USING (user_id, sale_phase_id)
WHERE coalesce(c.quantity, 0) <> coalesce(held.quantity, 0) OR c.quantity > c.per_user_limit;

\echo '--- #3 Hold quá hạn > 30s vẫn ACTIVE (sweeper chậm/hỏng)'
SELECT id, user_id, expires_at FROM hold
WHERE performance_id = :perf AND status = 'ACTIVE' AND expires_at < now() - interval '30 seconds';

\echo '--- Đơn ↔ vé: hold CONVERTED khi và chỉ khi có đơn đã trả tiền (kể cả đã hoàn vì suất diễn huỷ)'
SELECT h.id AS hold_id, h.status AS hold_status, o.id AS order_id, o.status AS order_status
FROM hold h LEFT JOIN orders o ON o.hold_id = h.id
WHERE h.performance_id = :perf
  AND (h.status = 'CONVERTED') <> (coalesce(o.status, '') IN ('PAID', 'TICKET_ISSUED', 'REFUNDED'))
UNION ALL
SELECT o.hold_id, NULL, o.id, o.status FROM orders o
WHERE o.performance_id = :perf AND o.status IN ('PAID', 'TICKET_ISSUED', 'REFUNDED')
  AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.id = o.hold_id);
