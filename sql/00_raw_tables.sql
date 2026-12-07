-- =====================================================================================================
-- T24 IF event consumer - raw staging table
-- Run as the application schema user (T24_IF).  Order: 00_raw_tables.sql, then 10_event_tables.sql
-- =====================================================================================================

-- Sanity check: the generated typed-table names are up to ~40 characters long, which needs
-- Oracle 12.2+ with COMPATIBLE >= 12.2 (normal for 19c).  Fails early with a clear message otherwise.
-- (Needs SELECT on V$PARAMETER; if you do not have it, just run:  SELECT value FROM v$parameter WHERE name='compatible'
--  as a DBA and make sure it is 12.2 or higher, then delete this block.)
DECLARE
  v_compat VARCHAR2(100);
BEGIN
  SELECT value INTO v_compat FROM v$parameter WHERE name = 'compatible';
  IF TO_NUMBER(REGEXP_SUBSTR(v_compat, '^[0-9]+')) < 12
     OR (TO_NUMBER(REGEXP_SUBSTR(v_compat, '^[0-9]+')) = 12
         AND TO_NUMBER(REGEXP_SUBSTR(v_compat, '[0-9]+', 1, 2)) < 2) THEN
    RAISE_APPLICATION_ERROR(-20001, 'COMPATIBLE=' || v_compat || ' : identifiers >30 chars need 12.2+');
  END IF;
END;
/

CREATE TABLE T24_EVENT_RAW (
  RAW_ID        NUMBER GENERATED ALWAYS AS IDENTITY NOT NULL,
  QMGR          VARCHAR2(48)   NOT NULL,                    -- queue manager the message came from
  QUEUE_NAME    VARCHAR2(48)   NOT NULL,
  MSG_ID        RAW(24)        NOT NULL,                    -- MQMD.MsgId: idempotency key (see UQ below)
  CORREL_ID     RAW(24),
  MQ_PUT_TIME   TIMESTAMP(3),                               -- MQMD.PutDateTime (converted to the consumer JVM's time zone)
  RECEIVED_AT   TIMESTAMP(3)   DEFAULT SYSTIMESTAMP NOT NULL,
  MQ_FORMAT     VARCHAR2(8),                                -- MQMD.Format (MQSTR, MQHRF2 = JMS/RFH2 header present ...)
  MQ_CCSID      NUMBER(10),
  CHARSET_USED  VARCHAR2(200),                              -- charset the consumer actually used to decode the bytes, and why (handover 5)
  BACKOUT_COUNT NUMBER(5),
  PAYLOAD_BYTES NUMBER(10),
  EVENT_TYPE    VARCHAR2(100),                              -- root element of the XML (e.g. JCCFTCardUpdate / BatchJCCFTCardUpdate)
  PAYLOAD       CLOB,                                       -- the XML as text (RFH2 header stripped)
  MSG_BYTES     BLOB,                                       -- the message bytes exactly as MQ delivered them (lossless)
  STATUS        VARCHAR2(12)   DEFAULT 'NEW' NOT NULL,      -- NEW -> PROCESSING -> PROCESSED | ERROR
  CLAIMED_BY    VARCHAR2(100),                              -- processor worker that currently owns the row
  CLAIMED_AT    TIMESTAMP(3),
  ATTEMPTS      NUMBER(5)      DEFAULT 0 NOT NULL,
  PROCESSED_AT  TIMESTAMP(3),
  ERROR_MSG     VARCHAR2(4000),
  CONSTRAINT PK_T24_EVENT_RAW PRIMARY KEY (RAW_ID),
  CONSTRAINT UQ_T24_EVENT_RAW_MSG UNIQUE (QMGR, QUEUE_NAME, MSG_ID),
  CONSTRAINT CK_T24_EVENT_RAW_STATUS CHECK (STATUS IN ('NEW', 'PROCESSING', 'PROCESSED', 'ERROR'))
);

-- Processor polling: "give me the oldest NEW rows" / "which rows do I own" / "who is stuck"
CREATE INDEX IX_T24_EVENT_RAW_STATUS ON T24_EVENT_RAW (STATUS, RAW_ID);

-- CHARSET_USED was VARCHAR2(40) in older copies of this script: too short for a Greek message, whose value
-- "ISO-8859-7 (MQ CCSID 813; declared UTF-8 does not fit the bytes)" has 64 characters (ORA-12899, seen on mqr22 on
-- 21 Oct 2026; FunctionalTest repeats it). The handover (section 5) gives VARCHAR2(200). For a table created with 40:
--   SELECT DATA_LENGTH FROM USER_TAB_COLUMNS WHERE TABLE_NAME = 'T24_EVENT_RAW' AND COLUMN_NAME = 'CHARSET_USED';
--   ALTER TABLE T24_EVENT_RAW MODIFY (CHARSET_USED VARCHAR2(200));

COMMENT ON TABLE  T24_EVENT_RAW IS 'Every message received from the T24 IF MQ queue(s), stored unchanged before any parsing.';
COMMENT ON COLUMN T24_EVENT_RAW.MSG_ID IS 'MQ message id; with QMGR+QUEUE_NAME it makes redelivered messages idempotent.';
COMMENT ON COLUMN T24_EVENT_RAW.STATUS IS 'NEW=waiting for typed load, PROCESSING=claimed by a processor, PROCESSED=typed tables loaded, ERROR=see ERROR_MSG';
