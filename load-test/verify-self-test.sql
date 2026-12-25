-- Proves that the rules in verify.sql can fail: breaks the data in one way at a time and undoes it again.
-- Prints one line for each fault that the expected rule missed. Only for the disposable load-test database.
\set ON_ERROR_STOP on
CREATE FUNCTION load_test.missed(expected text, fault text) RETURNS text LANGUAGE plpgsql AS $$
DECLARE before bigint; after bigint; changed bigint;
BEGIN
    SELECT failures INTO STRICT before FROM load_test.checks WHERE name = expected;
    BEGIN
        EXECUTE fault;
        GET DIAGNOSTICS changed = ROW_COUNT;
        SELECT failures INTO STRICT after FROM load_test.checks WHERE name = expected;
        RAISE EXCEPTION USING ERRCODE = 'KP001', MESSAGE = 'undo';
    EXCEPTION WHEN SQLSTATE 'KP001' THEN NULL;
    END;
    RETURN CASE WHEN changed = 0 THEN 'not tested: ' || expected WHEN after <= before THEN 'missed: ' || expected END;
END $$;

WITH faults (expected, fault) AS (VALUES
    ('accepted payment is missing or different', $f$INSERT INTO load_test.accepted SELECT kind, merchant, gen_random_uuid(), NULL, 'lost', amount FROM load_test.accepted WHERE kind = 'payment' LIMIT 1$f$),
    ('accepted payment is missing or different', $f$UPDATE load_test.accepted SET amount = amount + 1 WHERE ctid = (SELECT ctid FROM load_test.accepted WHERE kind = 'payment' LIMIT 1)$f$),
    ('accepted capture is missing', $f$UPDATE payments SET status = 'AUTHORIZED' WHERE id = (SELECT payment FROM load_test.accepted WHERE kind = 'capture' LIMIT 1)$f$),
    ('accepted refund is missing or different', $f$UPDATE load_test.accepted SET refund = gen_random_uuid() WHERE ctid = (SELECT ctid FROM load_test.accepted WHERE kind = 'refund' LIMIT 1)$f$),
    ('the run created no payments', $f$DELETE FROM load_test.accepted$f$),
    ('payment that the load generator was never told about', $f$DELETE FROM load_test.accepted WHERE payment = (SELECT payment FROM load_test.accepted LIMIT 1)$f$),
    ('capture that the load generator was never told about', $f$DELETE FROM load_test.accepted WHERE ctid = (SELECT ctid FROM load_test.accepted WHERE kind = 'capture' LIMIT 1)$f$),
    ('refund that the load generator was never told about', $f$DELETE FROM load_test.accepted WHERE refund = (SELECT refund FROM load_test.accepted WHERE kind = 'refund' LIMIT 1)$f$),
    ('authorized payment was not captured', $f$UPDATE payments SET status = 'AUTHORIZED' WHERE id = (SELECT id FROM payments WHERE status = 'CAPTURED' LIMIT 1)$f$),
    ('payment is not final', $f$UPDATE payments SET status = 'PROCESSING' WHERE id = (SELECT id FROM payments WHERE status = 'DECLINED' LIMIT 1)$f$),
    ('payment has the wrong outcome', $f$UPDATE payments SET status = 'DECLINED' WHERE id = (SELECT id FROM payments WHERE status = 'FAILED' LIMIT 1)$f$),
    ('one key returned different payments', $f$INSERT INTO load_test.accepted SELECT kind, merchant, gen_random_uuid(), NULL, key, amount FROM load_test.accepted WHERE kind = 'payment' LIMIT 1$f$),
    ('one refund key returned different refunds', $f$INSERT INTO load_test.accepted SELECT kind, merchant, payment, gen_random_uuid(), key, amount FROM load_test.accepted WHERE kind = 'refund' LIMIT 1$f$),
    ('payment without a finished simulator operation', $f$DELETE FROM simulated_authorization_operations WHERE payment_id = (SELECT id FROM payments WHERE status = 'DECLINED' LIMIT 1)$f$),
    ('payment without exactly one consumer marker', $f$INSERT INTO consumed_events SELECT gen_random_uuid(), consumer_group, payment_id, event_type, status, now() FROM consumed_events LIMIT 1$f$),
    ('payment without exactly one consumer marker', $f$DELETE FROM consumed_events WHERE event_id = (SELECT event_id FROM consumed_events LIMIT 1)$f$),
    ('capture without exactly one correct journal', $f$UPDATE journals SET source_id = 'gone' WHERE id = (SELECT id FROM journals WHERE source_type = 'PAYMENT_CAPTURE' LIMIT 1)$f$),
    ('capture without exactly one correct journal', $f$INSERT INTO journals (journal_number, source_type, source_id, event_id, merchant_id, description) SELECT 'again', source_type, source_id, gen_random_uuid(), merchant_id, 'again' FROM journals WHERE source_type = 'PAYMENT_CAPTURE' LIMIT 1$f$),
    ('refund without exactly one correct journal', $f$UPDATE journals SET source_id = 'gone' WHERE id = (SELECT id FROM journals WHERE source_type = 'PAYMENT_REFUND' LIMIT 1)$f$),
    ('journal without a capture or refund', $f$UPDATE journals SET source_id = 'gone' WHERE id = (SELECT id FROM journals LIMIT 1)$f$),
    ('journal does not balance', $f$UPDATE ledger_entries SET amount_cents = amount_cents + 1 WHERE id = (SELECT id FROM ledger_entries LIMIT 1)$f$),
    ('refunds do not match the payment', $f$UPDATE refunds SET amount_cents = 5000 WHERE id = (SELECT id FROM refunds LIMIT 1)$f$),
    ('refunds do not match the payment', $f$UPDATE payments SET status = 'REFUNDED' WHERE id = (SELECT id FROM payments WHERE status = 'CAPTURED' LIMIT 1)$f$),
    ('competing refunds did not end with exactly two', $f$INSERT INTO refunds (payment_id, merchant_id, amount_cents, currency, idempotency_key) SELECT payment_id, merchant_id, 100, currency, 'third' FROM refunds LIMIT 1$f$),
    ('event was not published', $f$UPDATE payment_events_outbox SET status = 'QUARANTINED' WHERE id = (SELECT id FROM payment_events_outbox LIMIT 1)$f$),
    ('event had to be sent again', $f$INSERT INTO payment_event_resends SELECT id, 1, aggregate_id::uuid, 'CREATED', 'NONE', published_at FROM payment_events_outbox LIMIT 1$f$),
    ('payment, capture or refund without exactly one event', $f$DELETE FROM payment_events_outbox WHERE id = (SELECT id FROM payment_events_outbox LIMIT 1)$f$),
    ('payment, capture or refund without exactly one event', $f$UPDATE payment_events_outbox SET aggregate_id = (SELECT max(aggregate_id) FROM payment_events_outbox WHERE event_type = 'PaymentRefundedEvent')
        WHERE id = (SELECT id FROM payment_events_outbox WHERE event_type = 'PaymentRefundedEvent' ORDER BY aggregate_id LIMIT 1)$f$),
    ('payment, capture or refund without exactly one event', $f$INSERT INTO payment_events_outbox (aggregate_type, aggregate_id, event_type, payload, status) SELECT aggregate_type, 'gone', event_type, payload, status FROM payment_events_outbox LIMIT 1$f$),
    ('dead letter for a payment that did not fail', $f$UPDATE dead_letter_events SET payment_id = (SELECT id FROM payments WHERE status = 'CAPTURED' LIMIT 1) WHERE id = (SELECT id FROM dead_letter_events LIMIT 1)$f$),
    ('failed payment without exactly one dead letter', $f$DELETE FROM dead_letter_events WHERE id = (SELECT id FROM dead_letter_events LIMIT 1)$f$)
)
SELECT result FROM faults CROSS JOIN LATERAL load_test.missed(expected, fault) result WHERE result IS NOT NULL
UNION ALL SELECT 'no fault for: ' || name FROM load_test.checks WHERE name NOT IN (SELECT expected FROM faults);
