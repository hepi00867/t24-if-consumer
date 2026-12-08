-- =====================================================================================================
-- T24 IF event consumer - routing table and outbox (handover document, sections 9.1 and 9.2)
-- Run as the application schema user (T24_IF) AFTER 00_raw_tables.sql and 10_event_tables.sql.
-- Hand-written on purpose: generator/xsd2ddl.py does NOT produce or overwrite this file.
--
-- After running it:
--   1. run.bat dbcheck                tables present; lists the routes and checks them (event type known? FILTER_SQL valid?)
--      (run.bat routes did the listing alone: PARKED, D15 in docs/routing/decisions.md)
--   2. run.bat route-dryrun last 20   shows what WOULD be queued for real stored events, with each payload (writes nothing)
--      run.bat route-dryrun save <id>  also inserts those rows with their status (only enabled routes). A running adapter
--                                      (adapter.enabled=true) then sends the PENDING ones: point the route at the stub first
--   3. set routing.enabled=true in config/consumer.properties and restart the consumer
--   4. switch routes on one at a time (sql/20_monitoring.sql query 12) and watch T24_OUTBOX
--   5. the webhook adapter (handover 9.3) sends them: adapter.enabled=true, then run.bat adapter (or run.bat all)
--
-- To remove again (UAT):  DROP TABLE T24_OUTBOX PURGE;  DROP TABLE T24_ROUTING PURGE;
-- =====================================================================================================

-- -----------------------------------------------------------------------------------------------------
-- T24_ROUTING: which job(s) an event belongs to, per queue and event type. One row per (queue, event, job).
-- A new queue or a new job is a new row; code changes only when a job needs a new payload shape.
-- -----------------------------------------------------------------------------------------------------
CREATE TABLE T24_ROUTING (
  ROUTE_ID            NUMBER GENERATED ALWAYS AS IDENTITY NOT NULL,
  QUEUE_NAME          VARCHAR2(48)   NOT NULL,              -- = T24_EVENT_RAW.QUEUE_NAME
  EVENT_TYPE          VARCHAR2(100)  NOT NULL,              -- event name, e.g. JCCDBCardRequest (never the Batch... wrapper)
  JOB_NAME            VARCHAR2(50)   NOT NULL,              -- the functionality, e.g. CARD_REPAYMENT
  TARGET_NAME         VARCHAR2(50)   NOT NULL,              -- the listener; the adapter resolves it (or uses WEBHOOK_URL)
  WEBHOOK_URL         VARCHAR2(500),                        -- optional; never put secrets here
  FILTER_SQL          VARCHAR2(1000),                       -- optional predicate on the event's main EV_ table, e.g. ACTION = 1
  -- PARKED (not in the handover, docs/routing/decisions.md):
  -- ACTIVE_FROM         TIMESTAMP(3)   DEFAULT SYSTIMESTAMP NOT NULL,   -- events received earlier are never routed
  ENABLED             CHAR(1)        DEFAULT 'N' NOT NULL,
  MAX_ATTEMPTS        NUMBER(3),                            -- adapter retry override; NULL = adapter default
  BACKOFF_INITIAL_MS  NUMBER(10),                           -- adapter retry override; NULL = adapter default
  BACKOFF_MAX_MS      NUMBER(10),                           -- adapter retry override; NULL = adapter default
  -- PARKED (D15, not in the handover; docs/routing/decisions.md):
  -- DESCRIPTION         VARCHAR2(400),
  CREATED_AT          TIMESTAMP(3)   DEFAULT SYSTIMESTAMP NOT NULL,
  UPDATED_AT          TIMESTAMP(3),
  CONSTRAINT PK_T24_ROUTING PRIMARY KEY (ROUTE_ID),
  CONSTRAINT UQ_T24_ROUTING UNIQUE (QUEUE_NAME, EVENT_TYPE, JOB_NAME),
  CONSTRAINT CK_T24_ROUTING_ENABLED CHECK (ENABLED IN ('Y', 'N')),
  CONSTRAINT CK_T24_ROUTING_ATTEMPTS CHECK (MAX_ATTEMPTS IS NULL OR MAX_ATTEMPTS > 0)
);

COMMENT ON TABLE  T24_ROUTING IS 'Which job(s) a T24 IF event belongs to, per queue and event type. Read by the processor every routing.refresh.seconds.';
COMMENT ON COLUMN T24_ROUTING.EVENT_TYPE IS 'Event name as in config/event-mapping.xml (e.g. JCCDBCardRequest). A Batch wrapper is resolved to its events.';
COMMENT ON COLUMN T24_ROUTING.FILTER_SQL IS 'Optional SQL predicate evaluated on the main EV_ table row of the event (RAW_ID, EVT_SEQ), e.g. ACTION = 1.';
-- PARKED (ACTIVE_FROM): COMMENT ON COLUMN T24_ROUTING.ACTIVE_FROM IS 'Events whose T24_EVENT_RAW.RECEIVED_AT is earlier are not routed, so a reload of old raw rows never forwards history. Set it to SYSTIMESTAMP when enabling.';
COMMENT ON COLUMN T24_ROUTING.ENABLED IS 'Y = route is used. N = ignored by the processor (still shown by run.bat route-dryrun).';
COMMENT ON COLUMN T24_ROUTING.TARGET_NAME IS 'Logical listener name; the adapter resolves it to a URL unless WEBHOOK_URL is set.';

-- -----------------------------------------------------------------------------------------------------
-- T24_OUTBOX: one row per event and route, to be delivered by the webhook adapter.
-- Written by the processor in the same transaction as the typed rows. STATUS is owned by the adapter after that.
-- No foreign key to T24_EVENT_RAW: raw rows are purged after 90 days, FAILED outbox rows are kept until resolved.
-- -----------------------------------------------------------------------------------------------------
CREATE TABLE T24_OUTBOX (
  OUTBOX_ID           NUMBER GENERATED ALWAYS AS IDENTITY NOT NULL,
  ROUTE_ID            NUMBER         NOT NULL,
  JOB_NAME            VARCHAR2(50)   NOT NULL,
  EVENT_NAME          VARCHAR2(100)  NOT NULL,
  SOURCE_RAW_ID       NUMBER         NOT NULL,              -- T24_EVENT_RAW.RAW_ID
  SOURCE_EVT_SEQ      NUMBER(10)     NOT NULL,              -- EVT_SEQ in the typed tables (1..n inside a Batch wrapper)
  SOURCE_EVENT_ID     VARCHAR2(1000 CHAR),                  -- EC_EVENT_ID of the event
  BUSINESS_KEY        VARCHAR2(1000 CHAR),                  -- T24_ID: CIF, request id, card number or FT reference
  PAYLOAD             CLOB           NOT NULL,              -- JSON per job (src/t24if/PayloadBuilder.java), see README "Routing"
  STATUS              VARCHAR2(10)   DEFAULT 'PENDING' NOT NULL,   -- routing binds PENDING, HELD or SKIPPED (docs/event_cycle.md)
  ATTEMPTS            NUMBER(5)      DEFAULT 0 NOT NULL,
  NEXT_ATTEMPT_AT     TIMESTAMP(3),
  CLAIMED_BY          VARCHAR2(100),
  CLAIMED_AT          TIMESTAMP(3),
  LAST_HTTP_STATUS    NUMBER(3),
  LAST_ERROR          VARCHAR2(4000),                       -- adapter: last attempt's error; routing: why HELD / SKIPPED (D17)
  CREATED_AT          TIMESTAMP(3)   DEFAULT SYSTIMESTAMP NOT NULL,
  SENT_AT             TIMESTAMP(3),
  CONSTRAINT PK_T24_OUTBOX PRIMARY KEY (OUTBOX_ID),
  CONSTRAINT UQ_T24_OUTBOX_SOURCE UNIQUE (ROUTE_ID, SOURCE_RAW_ID, SOURCE_EVT_SEQ),
  CONSTRAINT FK_T24_OUTBOX_ROUTE FOREIGN KEY (ROUTE_ID) REFERENCES T24_ROUTING (ROUTE_ID),
  CONSTRAINT CK_T24_OUTBOX_STATUS CHECK (STATUS IN ('PENDING', 'SENDING', 'SENT', 'RETRY', 'FAILED', 'HELD', 'SKIPPED'))
);

-- Adapter polling: "PENDING rows, or RETRY rows whose NEXT_ATTEMPT_AT has passed"
CREATE INDEX IX_T24_OUTBOX_STATUS ON T24_OUTBOX (STATUS, NEXT_ATTEMPT_AT);
-- Adapter ordering: "is an earlier row for this business key still RETRY/FAILED?"
CREATE INDEX IX_T24_OUTBOX_KEY ON T24_OUTBOX (JOB_NAME, BUSINESS_KEY, OUTBOX_ID);
-- Trace from a raw message to its outbox rows
CREATE INDEX IX_T24_OUTBOX_RAW ON T24_OUTBOX (SOURCE_RAW_ID);

COMMENT ON TABLE  T24_OUTBOX IS 'Events queued for webhook delivery, one row per event and route. Filled by the processor, sent by the adapter.';
COMMENT ON COLUMN T24_OUTBOX.STATUS IS 'PENDING=ready, SENDING=claimed by the adapter, SENT=listener confirmed, RETRY=temporary failure, FAILED=a person must act, HELD=waiting for data, SKIPPED=nothing to send';
COMMENT ON COLUMN T24_OUTBOX.PAYLOAD IS 'JSON: the handover 9.3 envelope without job_id, outbox_id, sent_at, attempt (the adapter adds them): job_name, event_name, source_raw_id, row_count, rows (cards table column names). Every value is text or null.';
COMMENT ON COLUMN T24_OUTBOX.BUSINESS_KEY IS 'T24_ID of the event. The adapter must not send a later row for a key while an earlier one is RETRY or FAILED.';

-- -----------------------------------------------------------------------------------------------------
-- Routes for the current queue (handover section 9.1). All start DISABLED: enable them one at a time.
-- JCCCRCardChange and JCCFTCardUpdateR have no route on purpose (decision pending): they stay in the typed
-- tables and are reported as "not routed" in the log and by sql/20_monitoring.sql query 14.
-- -----------------------------------------------------------------------------------------------------
-- PARKED (D15, DESCRIPTION): each insert also listed ", DESCRIPTION" and the text shown in the comment above it.
-- Customer data change -> T24_CUSTOMERS listener (PROCESSOR_FLAG 1)
INSERT INTO T24_ROUTING (QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL)
VALUES ('CYP_T24_JCC_FTCARD_OUT', 'JCCCustCardUpdate', 'CUSTOMER_UPDATE', 'CARDS_CUSTOMERS', NULL);

-- Debit card request -> T24_CARD_DETAILS listener. ACTION (T24 team, 8 Dec 2026, D30): 1 = New Base Card,
-- 2 = New Supplementary Card, 3 = Add/Amend/Delete Account(s). Existing databases: sql/32_route_card_request_actions.sql
INSERT INTO T24_ROUTING (QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL)
VALUES ('CYP_T24_JCC_FTCARD_OUT', 'JCCDBCardRequest', 'CARD_REQUEST', 'CARDS_CARD_DETAILS', 'ACTION IN (1, 2, 3)');

-- Debit card change (RECID = card number) -> T24_CARD_DETAILS listener
INSERT INTO T24_ROUTING (QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL)
VALUES ('CYP_T24_JCC_FTCARD_OUT', 'JCCDBCardChange', 'CARD_CHANGE', 'CARDS_CARD_DETAILS', NULL);

-- Card repayment -> T24_CARD_REPAYMENTS listener
INSERT INTO T24_ROUTING (QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL)
VALUES ('CYP_T24_JCC_FTCARD_OUT', 'JCCFTCardUpdate', 'CARD_REPAYMENT', 'CARDS_REPAYMENTS', NULL);

-- Card repayment, the other way a credit card is repaid (accounting entries, D28) -> the same T24_CARD_REPAYMENTS listener.
-- Same JOB_NAME, so the adapter keeps it in order with route 4 per REF_NO. On a schema that already has T24_ROUTING
-- (UAT) run sql/31_add_route_JCCCardAccounting.sql instead.
INSERT INTO T24_ROUTING (QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL)
VALUES ('CYP_T24_JCC_FTCARD_OUT', 'JCCCardAccounting', 'CARD_REPAYMENT', 'CARDS_REPAYMENTS', NULL);

COMMIT;
