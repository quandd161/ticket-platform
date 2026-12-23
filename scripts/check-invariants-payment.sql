-- Tiền ↔ đơn. Mỗi truy vấn trả về 0 dòng = OK. Cách chạy: xem check-invariants.sql.

\echo '--- #4 Đơn có > 1 payment SUCCEEDED (partial unique index đã chặn; kiểm tra phòng hờ)'
SELECT p.order_id, count(*) FROM payment p JOIN orders o ON o.id = p.order_id
WHERE o.performance_id = :perf AND p.status IN ('RECEIVED', 'SUCCEEDED')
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
  AND (p.status, g.status) NOT IN (('SUCCEEDED', 'SUCCEEDED'), ('RECEIVED', 'SUCCEEDED'), ('FAILED', 'FAILED'), ('FAILED', 'PENDING'),
                                   ('INITIATED', 'PENDING'), ('REFUNDED', 'REFUNDED'));

\echo '--- Đơn đã nhận tiền mà inventory chưa trả lời (chỉ khi chạy tách service)'
SELECT id AS order_id, updated_at FROM orders WHERE performance_id = :perf AND status = 'CONFIRMING';
