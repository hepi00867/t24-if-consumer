-- =====================================================================================================
-- Handy operational queries (run as T24_IF)
-- =====================================================================================================

-- 1. Where is everything?  (NEW should hover near 0 while the processor is running)
SELECT STATUS, COUNT(*) AS CNT, MIN(RECEIVED_AT) AS OLDEST, MAX(RECEIVED_AT) AS NEWEST
FROM   T24_EVENT_RAW GROUP BY STATUS ORDER BY STATUS;

-- 2. Throughput per minute, last hour
SELECT TRUNC(RECEIVED_AT, 'MI') AS MINUTE, COUNT(*) AS MSGS
FROM   T24_EVENT_RAW WHERE RECEIVED_AT > SYSTIMESTAMP - INTERVAL '1' HOUR
GROUP  BY TRUNC(RECEIVED_AT, 'MI') ORDER BY 1 DESC;

-- 3. Messages per event type and status
SELECT EVENT_TYPE, STATUS, COUNT(*) FROM T24_EVENT_RAW GROUP BY EVENT_TYPE, STATUS ORDER BY 1, 2;

-- 4. What went wrong?
SELECT RAW_ID, RECEIVED_AT, EVENT_TYPE, ATTEMPTS, SUBSTR(ERROR_MSG, 1, 300) AS ERROR_MSG
FROM   T24_EVENT_RAW WHERE STATUS = 'ERROR' ORDER BY RAW_ID DESC FETCH FIRST 50 ROWS ONLY;

-- 5. Look at the original XML of one message
SELECT PAYLOAD FROM T24_EVENT_RAW WHERE RAW_ID = :raw_id;

-- 6. REPROCESS errors after fixing the cause (column too short, mapping fix, ...):
--    the processor deletes any typed rows of that message first, so this is safe to repeat.
-- UPDATE T24_EVENT_RAW SET STATUS = 'NEW', ERROR_MSG = NULL WHERE STATUS = 'ERROR';
-- COMMIT;

-- 7. RELOAD everything into typed tables (e.g. after adding columns) - raw data is the source of truth:
-- UPDATE T24_EVENT_RAW SET STATUS = 'NEW', ERROR_MSG = NULL, PROCESSED_AT = NULL WHERE STATUS = 'PROCESSED';
-- COMMIT;

-- 8. Retention: purge raw rows older than 90 days that are fully processed (typed tables do not depend on them)
-- DELETE FROM T24_EVENT_RAW WHERE STATUS = 'PROCESSED' AND RECEIVED_AT < SYSTIMESTAMP - INTERVAL '90' DAY;
-- COMMIT;

-- 9. Rows stuck in PROCESSING (a worker died; they are auto-released after processor.stale.minutes)
SELECT RAW_ID, CLAIMED_BY, CLAIMED_AT FROM T24_EVENT_RAW WHERE STATUS = 'PROCESSING';

-- 10. Example business query: latest state of a card-to-card transfer event, with its multi-values
SELECT f.T24_ID, f.CARD_NUM, f.AMOUNT_CREDITED, f.EC_CREATION_TIME, i.INPUTTER
FROM   EV_JCCFTCARDUPDATE f
LEFT   JOIN EV_JCCFTCARDUPDATE_INPUTTER i ON i.RAW_ID = f.RAW_ID AND i.EVT_SEQ = f.EVT_SEQ
ORDER  BY f.EC_CREATION_TIME DESC FETCH FIRST 20 ROWS ONLY;
