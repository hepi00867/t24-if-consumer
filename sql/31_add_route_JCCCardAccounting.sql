-- Route JCCCardAccounting -> CARD_REPAYMENT (D28, 3 Dec 2026) on a T24_IF schema that already has T24_ROUTING (UAT).
-- A fresh install gets this route from 30_routing_outbox.sql and must not run this script.
-- Run ONCE as T24_IF, after sql/11_add_event_JCCCardAccounting.sql, and deploy the consumer build that contains the
-- JCCCardAccounting builder (PayloadBuilder.CardRepayment) BEFORE enabling the route: an older build reports the route
-- unusable, and with ENABLED='Y' every JCCCardAccounting message would go to ERROR.
-- The route starts DISABLED, like every seeded route (handover 9.7 step 5). Check it with run.bat route-dryrun, then:
--   UPDATE T24_ROUTING SET ENABLED = 'Y' WHERE EVENT_TYPE = 'JCCCardAccounting' AND JOB_NAME = 'CARD_REPAYMENT';
--   COMMIT;
-- The processor re-reads T24_ROUTING every routing.refresh.seconds; no restart needed.

INSERT INTO T24_ROUTING (QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL)
VALUES ('CYP_T24_JCC_FTCARD_OUT', 'JCCCardAccounting', 'CARD_REPAYMENT', 'CARDS_REPAYMENTS', NULL);

COMMIT;
