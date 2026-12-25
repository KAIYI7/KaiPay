-- Correctness after a run: load_test.checks counts the violations of each rule, and every count must be zero.
-- "accepted" holds what the load generator was told, so a payment, capture or refund that KaiPay lost is noticed.
-- That an event was published is KaiPay's own statement here; run.ps1 also counts the messages in Kafka.
CREATE SCHEMA load_test;
CREATE TABLE load_test.accepted (kind text, merchant uuid, payment uuid, refund uuid, key text, amount bigint);
\copy load_test.accepted FROM '/tmp/accepted.csv' WITH (FORMAT csv, NULL '')

CREATE VIEW load_test.checks AS
WITH refunded AS (
    SELECT payment_id, count(*) AS refunds, sum(amount_cents) AS total FROM refunds GROUP BY payment_id
), entries AS (
    SELECT journal_id, sum(amount_cents) FILTER (WHERE entry_type = 'DEBIT') AS debit,
           sum(amount_cents) FILTER (WHERE entry_type = 'CREDIT') AS credit FROM ledger_entries GROUP BY journal_id
), journal AS (
    SELECT j.source_type, j.source_id, count(*) AS journals, min(e.debit) AS debit,
           count(*) FILTER (WHERE e.debit IS DISTINCT FROM e.credit) AS unbalanced
    FROM journals j LEFT JOIN entries e ON e.journal_id = j.id GROUP BY j.source_type, j.source_id
), captured AS (
    SELECT * FROM payments WHERE status IN ('CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED')
), final AS (
    SELECT * FROM payments WHERE status NOT IN ('CREATED', 'PROCESSING')
), markers AS (
    SELECT payment_id, count(*) AS markers FROM consumed_events GROUP BY payment_id
), letters AS (
    SELECT payment_id, count(*) AS letters FROM dead_letter_events GROUP BY payment_id
)
-- Nothing lost
SELECT 'accepted payment is missing or different' AS name, count(*) AS failures
  FROM load_test.accepted a LEFT JOIN payments p
    ON p.id = a.payment AND p.merchant_id = a.merchant AND p.amount_cents = a.amount AND p.idempotency_key = a.key
  WHERE a.kind = 'payment' AND p.id IS NULL
UNION ALL SELECT 'accepted capture is missing', count(*)
  FROM load_test.accepted a LEFT JOIN captured p ON p.id = a.payment WHERE a.kind = 'capture' AND p.id IS NULL
UNION ALL SELECT 'accepted refund is missing or different', count(*)
  FROM load_test.accepted a LEFT JOIN refunds r
    ON r.id = a.refund AND r.payment_id = a.payment AND r.amount_cents = a.amount AND r.idempotency_key = a.key
  WHERE a.kind = 'refund' AND r.id IS NULL
UNION ALL SELECT 'the run created no payments',
  (NOT EXISTS (SELECT 1 FROM load_test.accepted WHERE kind = 'payment'))::int
UNION ALL SELECT 'payment that the load generator was never told about', count(*)
  FROM payments p WHERE NOT EXISTS (SELECT 1 FROM load_test.accepted a WHERE a.kind = 'payment' AND a.payment = p.id)
UNION ALL SELECT 'capture that the load generator was never told about', count(*)
  FROM captured p WHERE NOT EXISTS (SELECT 1 FROM load_test.accepted a WHERE a.kind = 'capture' AND a.payment = p.id)
UNION ALL SELECT 'refund that the load generator was never told about', count(*)
  FROM refunds r WHERE NOT EXISTS (SELECT 1 FROM load_test.accepted a WHERE a.kind = 'refund' AND a.refund = r.id)
-- Nothing left half done. Only the payments of RM30.00, which test the repeated key, are never captured.
UNION ALL SELECT 'authorized payment was not captured', count(*) FROM payments WHERE status = 'AUTHORIZED' AND amount_cents <> 3000
-- One final state
UNION ALL SELECT 'payment is not final', count(*) FROM payments WHERE status IN ('CREATED', 'PROCESSING')
UNION ALL SELECT 'payment has the wrong outcome', count(*) FROM final WHERE CASE amount_cents
  WHEN 666600 THEN status <> 'FAILED' WHEN 999900 THEN status <> 'DECLINED' ELSE status IN ('FAILED', 'DECLINED') END
-- No repeated effect
UNION ALL SELECT 'one key returned different payments', count(*) FROM (SELECT 1 FROM load_test.accepted
  WHERE kind = 'payment' GROUP BY merchant, key HAVING count(DISTINCT payment) > 1) x
UNION ALL SELECT 'one refund key returned different refunds', count(*) FROM (SELECT 1 FROM load_test.accepted
  WHERE kind = 'refund' GROUP BY merchant, key HAVING count(DISTINCT refund) > 1) x
UNION ALL SELECT 'payment without a finished simulator operation', count(*)
  FROM final p LEFT JOIN simulated_authorization_operations o ON o.payment_id = p.id AND o.disposition <> 'UNRESOLVED'
  WHERE o.payment_id IS NULL
UNION ALL SELECT 'payment without exactly one consumer marker', count(*)
  FROM final p LEFT JOIN markers m ON m.payment_id = p.id WHERE m.markers IS DISTINCT FROM 1
UNION ALL SELECT 'capture without exactly one correct journal', count(*)
  FROM captured p LEFT JOIN journal j ON j.source_type = 'PAYMENT_CAPTURE' AND j.source_id = p.id::text
  WHERE j.journals IS DISTINCT FROM 1 OR j.debit IS DISTINCT FROM p.amount_cents
UNION ALL SELECT 'refund without exactly one correct journal', count(*)
  FROM refunds r LEFT JOIN journal j ON j.source_type = 'PAYMENT_REFUND' AND j.source_id = r.id::text
  WHERE j.journals IS DISTINCT FROM 1 OR j.debit IS DISTINCT FROM r.amount_cents
UNION ALL SELECT 'journal without a capture or refund', count(*)
  FROM journal j LEFT JOIN captured p ON j.source_type = 'PAYMENT_CAPTURE' AND p.id::text = j.source_id
    LEFT JOIN refunds r ON j.source_type = 'PAYMENT_REFUND' AND r.id::text = j.source_id
  WHERE p.id IS NULL AND r.id IS NULL
-- Money
UNION ALL SELECT 'journal does not balance', COALESCE(sum(unbalanced), 0)::bigint FROM journal
UNION ALL SELECT 'refunds do not match the payment', count(*)
  FROM payments p LEFT JOIN refunded r ON r.payment_id = p.id
  WHERE COALESCE(r.total, 0) > p.amount_cents
     OR (r.total IS NULL AND p.status IN ('PARTIALLY_REFUNDED', 'REFUNDED'))
     OR (r.total < p.amount_cents AND p.status <> 'PARTIALLY_REFUNDED')
     OR (r.total = p.amount_cents AND p.status <> 'REFUNDED')
UNION ALL SELECT 'competing refunds did not end with exactly two', count(*)
  FROM captured p LEFT JOIN refunded r ON r.payment_id = p.id WHERE p.amount_cents = 1000 AND r.refunds IS DISTINCT FROM 2
-- Events
UNION ALL SELECT 'event was not published', count(*) FROM payment_events_outbox WHERE status <> 'PUBLISHED'
-- Possible only in long steps: after ten minutes recovery would finish the payment, and hide the defect that left it behind.
UNION ALL SELECT 'event had to be sent again', count(*) FROM payment_event_resends
UNION ALL SELECT 'payment, capture or refund without exactly one event', count(*)
  FROM (SELECT 'PaymentInitiatedEvent' AS event_type, id::text AS source FROM payments
        UNION ALL SELECT 'PaymentCapturedEvent', id::text FROM captured
        UNION ALL SELECT 'PaymentRefundedEvent', id::text FROM refunds) happened
  FULL JOIN (SELECT event_type, aggregate_id AS source, count(*) AS events FROM payment_events_outbox GROUP BY 1, 2) stored
    USING (event_type, source) WHERE happened.source IS NULL OR stored.events IS DISTINCT FROM 1
UNION ALL SELECT 'dead letter for a payment that did not fail', count(*)
  FROM dead_letter_events d LEFT JOIN payments p ON p.id = d.payment_id WHERE p.status IS DISTINCT FROM 'FAILED'
UNION ALL SELECT 'failed payment without exactly one dead letter', count(*)
  FROM payments p LEFT JOIN letters d ON d.payment_id = p.id WHERE p.status = 'FAILED' AND d.letters IS DISTINCT FROM 1;
