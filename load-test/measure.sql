-- One step's results from the database: what customers waited for, and how much work was finished in the step itself.
-- RM8,888 is separate: the simulator times out twice, so those payments take at least three seconds by design.
-- The rate leaves out the first third of the step, in which an empty system still absorbs more than it can sustain.
WITH step AS (
    SELECT started + make_interval(secs => :seconds / 3.0) AS settled, started + make_interval(secs => :seconds) AS ended
    FROM to_timestamp(:started_ms / 1000.0) AS started
), waited AS (
    SELECT p.amount_cents = 888800 AS slow, extract(epoch FROM c.processed_at - p.created_at) * 1000 AS ms
    FROM payments p JOIN consumed_events c ON c.payment_id = p.id WHERE starts_with(p.idempotency_key, :'step' || '-')
)
SELECT json_build_object(
    'payments', (SELECT count(*) FROM waited),
    'finalP50', (SELECT round(percentile_cont(0.50) WITHIN GROUP (ORDER BY ms)) FROM waited WHERE NOT slow),
    'finalP95', (SELECT round(percentile_cont(0.95) WITHIN GROUP (ORDER BY ms)) FROM waited WHERE NOT slow),
    'finalP99', (SELECT round(percentile_cont(0.99) WITHIN GROUP (ORDER BY ms)) FROM waited WHERE NOT slow),
    'finalMax', (SELECT round(max(ms)) FROM waited WHERE NOT slow),
    'slowP50', (SELECT round(percentile_cont(0.50) WITHIN GROUP (ORDER BY ms)) FROM waited WHERE slow),
    'finishedPerSecond', (SELECT round(count(*) / (:seconds * 2 / 3.0), 2) FROM consumed_events, step WHERE processed_at >= settled AND processed_at < ended),
    'waitingAtEnd', (SELECT count(*) FROM payments p JOIN consumed_events c ON c.payment_id = p.id, step WHERE p.created_at < ended AND c.processed_at >= ended),
    'drainSeconds', (SELECT round(greatest(0, extract(epoch FROM greatest(
        (SELECT max(processed_at) FROM consumed_events), (SELECT max(published_at) FROM payment_events_outbox)) - ended)), 1) FROM step));
