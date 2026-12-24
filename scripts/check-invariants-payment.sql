-- Tiền ↔ đơn. Mỗi truy vấn trả về 0 dòng = OK. Cách chạy: xem check-invariants.sql.

\echo '--- #4 Đơn có > 1 payment SUCCEEDED (partial unique index đã chặn; kiểm tra phòng hờ)'
SELECT p.order_id, count(*) FROM payment p JOIN orders o ON o.id = p.order_id
WHERE o.performance_id = :perf AND p.status IN ('RECEIVED', 'SUCCEEDED')
GROUP BY p.order_id HAVING count(*) > 1;

\echo '--- Đơn ↔ tiền: đơn đã trả tiền có đúng một payment được nhận (kể cả đã hoàn lại sau đó), và ngược lại'
SELECT o.id AS order_id, o.status, count(p.id) AS succeeded_payments
FROM orders o LEFT JOIN payment p ON p.order_id = o.id AND (p.status = 'SUCCEEDED' OR p.status = 'REFUNDED' AND p.refund_reason IS NULL)
WHERE o.performance_id = :perf
GROUP BY o.id, o.status
HAVING count(p.id) <> CASE WHEN o.status IN ('PAID', 'TICKET_ISSUED', 'REFUNDED') THEN 1 ELSE 0 END;

\echo '--- Tiền ở cổng giả lập khớp với payment (chờ webhook, đối soát và hoàn tiền xong rồi hãy chạy)'
SELECT p.id AS payment_id, p.status, g.status AS gateway_status
FROM payment p JOIN orders o ON o.id = p.order_id JOIN mock_gateway_payment g ON g.merchant_ref = p.id
WHERE o.performance_id = :perf
  AND (p.status, g.status) NOT IN (('SUCCEEDED', 'SUCCEEDED'), ('RECEIVED', 'SUCCEEDED'), ('FAILED', 'FAILED'), ('FAILED', 'PENDING'),
                                   ('INITIATED', 'PENDING'), ('REFUNDED', 'REFUNDED'));

\echo '--- Hoàn tiền của đơn đã nhận: cổng đã hoàn đúng tổng các lệnh hoàn (chạy khi đã gửi hết)'
SELECT p.id AS payment_id, p.amount, p.refund_requested, p.refunded, g.refunded_amount AS at_gateway
FROM payment p JOIN mock_gateway_payment g ON g.merchant_ref = p.id
WHERE p.order_id IN (SELECT id FROM orders WHERE performance_id = :perf UNION ALL SELECT id FROM resale_order WHERE performance_id = :perf)
  AND p.refund_reason IS NULL AND (p.refunded <> p.refund_requested OR g.refunded_amount <> p.refunded);

\echo '--- Đơn đã nhận tiền mà inventory chưa trả lời (chỉ khi chạy tách service)'
SELECT id AS order_id, updated_at FROM orders WHERE performance_id = :perf AND status = 'CONFIRMING';

\echo '--- Bán lại: đơn PAID có đúng một payment SUCCEEDED bằng giá, một vé mới thay vé cũ, một khoản trả người bán; đơn khác không có gì. Suất diễn huỷ: đơn REFUNDED, khoản trả CANCELLED'
SELECT o.id AS resale_order_id, o.status, count(DISTINCT p.id) AS payments, count(DISTINCT n.id) AS new_tickets, count(DISTINCT y.order_id) AS payouts
FROM resale_order o JOIN resale_listing l ON l.id = o.listing_id
LEFT JOIN payment p ON p.order_id = o.id AND p.kind = 'RESALE' AND (p.status = 'SUCCEEDED' OR p.status = 'REFUNDED' AND p.refund_reason IS NULL)
                    AND p.amount = o.price
LEFT JOIN ticket n ON n.id = o.new_ticket_id AND n.replaces = l.ticket_id AND n.user_id = o.buyer_id
LEFT JOIN resale_payout y ON y.order_id = o.id AND (y.status = 'CANCELLED') = (o.status = 'REFUNDED')
WHERE o.performance_id = :perf
GROUP BY o.id, o.status
HAVING (count(DISTINCT p.id), count(DISTINCT n.id), count(DISTINCT y.order_id))
       <> CASE WHEN o.status IN ('PAID', 'REFUNDED') THEN (1::bigint, 1::bigint, 1::bigint) ELSE (0::bigint, 0::bigint, 0::bigint) END;

\echo '--- Bán lại: người bán được chuyển tiền đúng số và không trả khi còn đang treo'
SELECT y.order_id, y.status, y.amount, g.amount AS sent
FROM resale_payout y JOIN resale_order o ON o.id = y.order_id LEFT JOIN mock_gateway_payout g ON g.merchant_ref = y.order_id
WHERE o.performance_id = :perf AND (y.status = 'PAID' AND g.amount IS DISTINCT FROM y.amount OR y.status IN ('WITHHELD', 'CANCELLED') AND g.merchant_ref IS NOT NULL);
