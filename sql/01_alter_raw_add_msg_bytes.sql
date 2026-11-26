-- Run ONCE if T24_EVENT_RAW was created before this column existed (fresh installs get it from 00_raw_tables.sql).
ALTER TABLE T24_EVENT_RAW ADD (MSG_BYTES BLOB);
COMMENT ON COLUMN T24_EVENT_RAW.MSG_BYTES IS 'Message bytes exactly as delivered by MQ (before any charset decoding).';
