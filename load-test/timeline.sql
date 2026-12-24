-- What happened to the payments in every two seconds, from the database: the metrics of an instance end when it does.
SELECT concat_ws(',', second,
    (SELECT count(*) FROM payments WHERE created_at > at - interval '2 seconds' AND created_at <= at) * 0.5,
    (SELECT count(*) FROM consumed_events WHERE processed_at > at - interval '2 seconds' AND processed_at <= at) * 0.5,
    (SELECT count(*) FROM payments p LEFT JOIN consumed_events c ON c.payment_id = p.id
        WHERE p.created_at <= at AND (c.processed_at IS NULL OR c.processed_at > at)))
FROM generate_series(:from_s, :until_s, 2) AS second, to_timestamp(second) AS at ORDER BY second;
