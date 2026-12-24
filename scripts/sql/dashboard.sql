-- Cách ngây thơ để làm dashboard: mỗi lần xem là cộng lại từ đầu trong DB bán hàng. Dùng cho scripts/bench-dashboard.sh.
SELECT (SELECT json_build_object('orders', count(*), 'revenue', sum(total_amount - refunded_amount), 'discount', sum(discount_amount))
        FROM orders WHERE performance_id = :perf AND status IN ('PAID', 'TICKET_ISSUED')),
       (SELECT json_agg(z) FROM (SELECT price_zone_id, count(*), count(*) FILTER (WHERE status = 'CHECKED_IN'), count(*) FILTER (WHERE status = 'VOID')
        FROM ticket WHERE performance_id = :perf GROUP BY price_zone_id) z),
       (SELECT json_agg(m) FROM (SELECT date_trunc('minute', paid_at), count(*), sum(total_amount - refunded_amount)
        FROM orders WHERE performance_id = :perf AND status IN ('PAID', 'TICKET_ISSUED') AND paid_at > now() - interval '1 hour' GROUP BY 1) m);
