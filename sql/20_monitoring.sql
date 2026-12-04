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

-- =====================================================================================================
-- Routing and outbox (sql/30_routing_outbox.sql, routing.enabled=true)
-- =====================================================================================================

-- 11. The routes (run.bat dbcheck and run.bat route-dryrun show the same, and check EVENT_TYPE and FILTER_SQL)
SELECT ROUTE_ID, ENABLED, QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL
FROM   T24_ROUTING ORDER BY ROUTE_ID;
--     PARKED (ACTIVE_FROM, docs/routing/decisions.md): the column list ended with ", ACTIVE_FROM"

-- 12. Switch a route ON. The processors pick the change up within routing.refresh.seconds (no restart).
--     ACTIVE_FROM is parked: a reprocess or reload (query 6/7) of OLDER messages now queues them too on every enabled
--     route. Before a reload, set routing.enabled=false (or switch the routes OFF), unless history must be forwarded.
-- UPDATE T24_ROUTING SET ENABLED = 'Y', UPDATED_AT = SYSTIMESTAMP WHERE ROUTE_ID = :route_id;
-- COMMIT;
--     PARKED (ACTIVE_FROM): the UPDATE also set "ACTIVE_FROM = SYSTIMESTAMP"
--     Switch a route OFF:
-- UPDATE T24_ROUTING SET ENABLED = 'N', UPDATED_AT = SYSTIMESTAMP WHERE ROUTE_ID = :route_id;
-- COMMIT;

-- 13. Outbox backlog per job and status
SELECT JOB_NAME, STATUS, COUNT(*) AS CNT, MIN(CREATED_AT) AS OLDEST, MAX(CREATED_AT) AS NEWEST
FROM   T24_OUTBOX GROUP BY JOB_NAME, STATUS ORDER BY 1, 2;

-- 14. Processed messages of the last 24 hours that produced no outbox row
--     (no route, route disabled, or FILTER_SQL not matched)
SELECT r.EVENT_TYPE, COUNT(*) AS MSGS, MAX(r.RAW_ID) AS LATEST_RAW_ID
FROM   T24_EVENT_RAW r
WHERE  r.STATUS = 'PROCESSED' AND r.RECEIVED_AT > SYSTIMESTAMP - INTERVAL '1' DAY
AND    NOT EXISTS (SELECT 1 FROM T24_OUTBOX o WHERE o.SOURCE_RAW_ID = r.RAW_ID)
GROUP  BY r.EVENT_TYPE ORDER BY 1;

-- 15. Rows that need a person: FAILED (retries exhausted / permanent error) and HELD (waiting for data; the reason is
--     in LAST_ERROR, D17). Routing also logs "ALERT: ... queued as HELD" for each one (handover 9.2)
SELECT OUTBOX_ID, JOB_NAME, BUSINESS_KEY, STATUS, ATTEMPTS, LAST_HTTP_STATUS, SUBSTR(LAST_ERROR, 1, 300) AS LAST_ERROR,
       SOURCE_RAW_ID, CREATED_AT
FROM   T24_OUTBOX WHERE STATUS IN ('FAILED', 'HELD') ORDER BY OUTBOX_ID DESC FETCH FIRST 50 ROWS ONLY;

-- 16. Outbox rows of one raw message, with the payload
SELECT OUTBOX_ID, ROUTE_ID, JOB_NAME, SOURCE_EVT_SEQ, STATUS, PAYLOAD FROM T24_OUTBOX WHERE SOURCE_RAW_ID = :raw_id;

-- 17. Replay a FAILED row after the cause is fixed (handover 9.4; safe: the listeners are idempotent).
--     Same as: run.bat outbox-retry <id>. FAILED rows only (A17): a HELD row is rebuilt by routing (query 18),
--     a SKIPPED row has nothing to send.
-- UPDATE T24_OUTBOX SET STATUS = 'PENDING', ATTEMPTS = 0, NEXT_ATTEMPT_AT = NULL, CLAIMED_BY = NULL,
--        LAST_HTTP_STATUS = NULL, LAST_ERROR = NULL WHERE OUTBOX_ID = :outbox_id AND STATUS = 'FAILED';
-- COMMIT;

-- 18. Rebuild a payload after a mapping fix, or release a HELD row once its data exists (D6 is open: nothing does it
--     automatically). Reprocessing (query 6/7) KEEPS an existing outbox row unchanged (unique key ROUTE_ID +
--     SOURCE_RAW_ID + SOURCE_EVT_SEQ). Delete the unsent row first, then reprocess, or, without reprocessing the typed
--     rows, run: run.bat route-dryrun save <raw_id>   (it rebuilds the row with today's data and status):
-- DELETE FROM T24_OUTBOX WHERE SOURCE_RAW_ID = :raw_id AND STATUS IN ('PENDING', 'RETRY', 'FAILED', 'HELD');
-- UPDATE T24_EVENT_RAW SET STATUS = 'NEW', ERROR_MSG = NULL WHERE RAW_ID = :raw_id;
-- COMMIT;

-- 19. Retention: purge delivered / skipped rows after 90 days. FAILED rows stay until someone resolves them.
-- DELETE FROM T24_OUTBOX WHERE STATUS IN ('SENT', 'SKIPPED') AND CREATED_AT < SYSTIMESTAMP - INTERVAL '90' DAY;
-- COMMIT;

-- =====================================================================================================
-- Webhook adapter (handover 9.3, 9.4): queries 20-22. Replay: query 17. Rows that need a person: query 15.
-- =====================================================================================================

-- 20. Rows waiting longest, and rows in flight. SENDING older than adapter.stale.minutes (15) is released automatically.
SELECT OUTBOX_ID, ROUTE_ID, JOB_NAME, BUSINESS_KEY, STATUS, ATTEMPTS, NEXT_ATTEMPT_AT, CLAIMED_BY, CLAIMED_AT, CREATED_AT,
       LAST_HTTP_STATUS, SUBSTR(LAST_ERROR, 1, 200) AS LAST_ERROR
FROM   T24_OUTBOX WHERE STATUS IN ('PENDING', 'RETRY', 'SENDING') ORDER BY OUTBOX_ID FETCH FIRST 50 ROWS ONLY;

-- 21. (Removed 1 Dec: "unblock a key by marking a row SKIPPED by hand" is outside the handover, O17 in
--     docs/adapter/adapter.md. A FAILED row that holds its key is replayed with query 17.)

-- 22. Backlog age, for the handover 9.4 alert "when the oldest PENDING or RETRY row is older than an agreed limit"
--     (the limit and who is alerted: decision A15). = V27 in docs/adapter/db-changes-and-queries.md.
SELECT JOB_NAME, STATUS, COUNT(*) AS cnt, MIN(CREATED_AT) AS oldest,
       ROUND((CAST(SYSTIMESTAMP AS DATE) - CAST(MIN(CREATED_AT) AS DATE)) * 24 * 60) AS oldest_age_min
FROM   T24_OUTBOX WHERE STATUS IN ('PENDING', 'RETRY')
GROUP  BY JOB_NAME, STATUS ORDER BY oldest;
