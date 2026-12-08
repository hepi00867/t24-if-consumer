-- =====================================================================================================
-- D30 (8 Dec 2026): route every debit card request ACTION, not only new base cards.
-- T24 team: ACTION on MB2.H.DBCARD.REQUEST is
--   1 = New Base Card, 2 = New Supplementary Card, 3 = Add/Amend/Delete Account(s)
-- Run as T24_IF. The processors pick the change up within routing.refresh.seconds (no restart).
-- =====================================================================================================

-- before: FILTER_SQL = 'ACTION = 1'
SELECT ROUTE_ID, EVENT_TYPE, JOB_NAME, FILTER_SQL, ENABLED FROM T24_ROUTING
WHERE QUEUE_NAME = 'CYP_T24_JCC_FTCARD_OUT' AND EVENT_TYPE = 'JCCDBCardRequest';

UPDATE T24_ROUTING SET FILTER_SQL = 'ACTION IN (1, 2, 3)', UPDATED_AT = SYSTIMESTAMP
WHERE QUEUE_NAME = 'CYP_T24_JCC_FTCARD_OUT' AND EVENT_TYPE = 'JCCDBCardRequest' AND JOB_NAME = 'CARD_REQUEST';
COMMIT;

-- Card requests already PROCESSED that the old filter left out (ACTION 2 or 3), e.g. raw 172:
SELECT r.RAW_ID, e.EVT_SEQ, e.ACTION
FROM T24_EVENT_RAW r JOIN EV_JCCDBCARDREQUEST e ON e.RAW_ID = r.RAW_ID
WHERE r.STATUS = 'PROCESSED' AND e.ACTION IN (2, 3)
  AND NOT EXISTS (SELECT 1 FROM T24_OUTBOX o WHERE o.SOURCE_RAW_ID = e.RAW_ID AND o.SOURCE_EVT_SEQ = e.EVT_SEQ)
ORDER BY r.RAW_ID;

-- To queue them now (optional; with adapter.enabled=true they are SENT to the listener):
--   run.bat route-dryrun save <raw_id> <raw_id> ...
-- route-dryrun save inserts only those rows and leaves every other message alone.
