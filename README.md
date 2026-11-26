# T24 IF event consumer: IBM MQ → Oracle

Reads the XML events that Temenos T24 Integration Framework (R22) puts on an IBM MQ queue and stores them in Oracle:

1. **Stage 1 (receive):** every message is stored unchanged in `T24_EVENT_RAW`, then removed from the queue.
2. **Stage 2 (process):** each raw message is parsed and loaded into typed tables, one set per XSD.

```
 T24 IF ──► MQ queue ──► [receiver]  ──► T24_EVENT_RAW (CLOB, status NEW) ──► [processor] ──► EV_<EVENT>            main table, 1 row per event
            CYP_T24_…     MQGET syncpoint   unique on MQ MsgId                  claims rows       EV_<EVENT>_<LIST>     child tables for multi-values
                          → DB commit                                            parses XML        (status PROCESSED / ERROR)
                          → MQ commit
```

## Why it is built this way

| Concern | How it is handled |
|---|---|
| **No lost events** | MQGET under syncpoint. The MQ commit happens only *after* the Oracle commit. Any failure rolls both back and the messages stay on the queue. |
| **No duplicates** | If the process dies between the Oracle commit and the MQ commit, MQ redelivers the message. The unique key `(QMGR, QUEUE_NAME, MSG_ID)` makes the second insert a no-op. |
| **A bad message never blocks the queue** | Stage 1 stores *anything*. Parse or conversion problems only affect stage 2, which marks that one row `ERROR` with the reason and carries on. Fix the cause, set the row back to `NEW`, and it is reloaded. |
| **Scale-out** | Processors claim rows with one `UPDATE … NEW→PROCESSING`, so any number of threads or JVMs can run together. Several receiver threads or JVMs can also share a queue. |
| **Typed tables are an event history** | They are append-only (one row per event received), not "current state", so processing order across threads cannot corrupt anything. Order by `EC_CREATION_TIME` or `RAW_ID` when you query. |
| **New XSD or changed XSD** | Re-run `generator/xsd2ddl.py`. The Java code has no per-event logic; it is driven by `config/event-mapping.xml`. |

## Folder contents

```
config/consumer.properties   settings (MQ, Oracle, tuning). Passwords go in environment variables, not here.
config/event-mapping.xml     GENERATED from the XSDs - tells the Java code which XML path goes to which column
sql/00_raw_tables.sql        T24_EVENT_RAW
sql/01_alter_raw_add_msg_bytes.sql  one-off ALTER for databases created before MSG_BYTES existed
sql/10_event_tables.sql      GENERATED typed tables (35 tables for the 6 events)
sql/20_monitoring.sql        monitoring / reprocess / purge queries
sql/90_drop_event_tables.sql GENERATED, UAT convenience
docs/data-dictionary.md      GENERATED: every table/column, its XML path and its T24 source field
generator/                   xsd2ddl.py (DDL + mapping + dictionary), gen_samples.py (synthetic XML, validated against the XSDs)
schemas/                     your XSDs
samples/                     12 synthetic XML files (single + batch for each event), all valid against the XSDs
src/t24if/*.java             the consumer
build.bat / run.bat          Windows build and launcher
```

## Setup (Windows, JDK 17)

**1. Database.** As `T24_IF` (needs CREATE SESSION, CREATE TABLE, and quota on its tablespace):
```
sqlplus T24_IF@PROD_APEX.WORLD @sql/00_raw_tables.sql
sqlplus T24_IF@PROD_APEX.WORLD @sql/10_event_tables.sql
```
`00_raw_tables.sql` starts with a check that `COMPATIBLE >= 12.2`. The generated names reach about 40 characters, which needs that. It is normal for 19c.

**2. Jars.** Follow `lib/README.txt`. In short: copy 5 jars from your `lib.zip`, **add `ojdbc8.jar`** (it was not in `lib.zip`), and **do not use `lib\*`**. Your `lib.zip` also contains MQ 5.3/6.0 jars (`com.ibm.mq_2012.jar`, `com.ibm.mq_old.jar`, `com.ibm.mqjms.jar`, `MQFile.jar` …) that conflict with the 9.3 client. `run.bat` already builds a clean classpath.

**3. Settings.** Check `config/consumer.properties` (MQ values are pre-filled from what you sent). Then, in the cmd window you will run it from:
```
set T24IF_DB_PASSWORD=********
:: only if the MQ channel requires a user/password:
:: set T24IF_MQ_PASSWORD=********
```

**4. Build and test, in this order. Each step is safe.**
```
build.bat
run.bat selftest     :: offline: parses the 12 sample files + decoding tests (no MQ, no Oracle)
run.bat check        :: Oracle login, tables exist?, MQ connect, queue depth (touches no message)
run.bat browse       :: COPIES queue messages into T24_EVENT_RAW and leaves them on the queue; safe to repeat
run.bat process      :: loads those raw rows into the typed tables  -> look at them with sql/20_monitoring.sql
```
When the typed data looks right for the real messages:
```
run.bat all          :: production mode: receive (removes from queue after DB commit) + process
```
`run.bat parse some-real-message.xml` shows exactly which rows a given XML file would produce, offline.
Ctrl+C stops cleanly after the current batch.

## Reading the data

Main table `EV_<EVENT>`: one row per event, key `(RAW_ID, EVT_SEQ)`. `RAW_ID` points to `T24_EVENT_RAW`; `EVT_SEQ` is 1, or 1..n when T24 sends a `Batch…` wrapper with several events.

Columns:
- `EC_*` are the common event header fields (`EC_EVENT_ID`, `EC_CREATION_TIME`, `EC_OPERATOR` …).
- `T24_ID` is the T24 record `@ID`.
- All other columns are the business fields, named in snake_case after the XML element.
- Each column carries a comment with its T24 source field, e.g. `FUNDS.TRANSFER: CARD.NUM`.

Child tables `EV_<EVENT>_<LIST>`: one row per repeating value, key `(RAW_ID, EVT_SEQ, SEQ)`, with the T24 multi-value index in `*_IDX` columns (and the sub-value index for `…SubGroup` structures such as `CUST_OFF_PHONE`). See `docs/data-dictionary.md` for everything.

## Type mapping

| XSD | Oracle | Notes |
|---|---|---|
| `xsd:string` | `VARCHAR2(1000 CHAR)` | Longer values are rejected with a clear message in `ERROR_MSG`. Re-run the generator with `--string-len` or `ALTER` the column. |
| `xsd:decimal`, `xsd:integer` | `NUMBER` / `NUMBER(38)` | **`cardNum` is `xsd:decimal` in the XSD, so leading zeros are lost.** If you need the exact card string, ask the T24 side to change it to `xsd:string`. |
| `xsd:date` | `DATE` | Any timezone suffix is ignored. |
| `xsd:dateTime` | `TIMESTAMP(3)` | Values that carry a UTC offset (e.g. `...Z`) are converted to the consumer's local zone (`timestamps.zone`); values without an offset are stored as sent. |

Empty XML elements become `NULL`.

## Operations

- **Backlog:** query 1 in `sql/20_monitoring.sql`. `NEW` should stay near 0 while the processor runs.
- **Errors:** query 4 shows them. After fixing the cause, run query 6 to reprocess (safe to repeat).
- **Reload everything** from raw (query 7), for example after adding columns.
- **Throughput:** the defaults handle 10–20 msg/s with plenty of headroom. To scale up, raise `mq.batch.size` first, then `processor.threads`, then `mq.receiver.threads`, or start a second `run.bat all`.
- **Retention:** query 8. The typed tables do not depend on `T24_EVENT_RAW`, so old raw rows can be purged.
- **Service:** to run unattended on Windows, wrap `run.bat all` with NSSM or Task Scheduler and set the `T24IF_*` environment variables on that service.
- **Credentials and access:** nothing is stored in code. MQ side: the channel user needs `+get +browse +inq +dsp` on the queue (plus `+put` on the backout queue if you enable it). Oracle side: `T24_IF` only.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| `MQRC_HOST_NOT_AVAILABLE (2538)` | Wrong IP/port, or a firewall between `mqr22` and `10.29.112.25:1414`. |
| `MQRC_NOT_AUTHORIZED (2035)` | CHLAUTH / OAM rules. Ask the MQ admin to authorise the channel user (or set `mq.user`) for the queue manager and queue. |
| `MQRC_UNKNOWN_CHANNEL_NAME (2540)` / `MQRC_Q_MGR_NAME_ERROR (2058)` | Channel or queue manager name mismatch (case-sensitive). |
| `MQRC_UNKNOWN_OBJECT_NAME (2085)` | Queue name wrong or not defined on that queue manager. |
| `MQRC_GET_INHIBITED (2016)` | The queue is get-inhibited. |
| `No suitable driver found for jdbc:oracle…` | `ojdbc8.jar` missing from `lib\`. |
| `ORA-12541` / `ORA-12514` | Listener or service name. Test `Test-NetConnection CYTSAPP -Port 1556` from `mqr22`. |
| `ORA-00942` on `T24_EVENT_RAW` | `sql/00_raw_tables.sql` not run in the `T24_IF` schema. |
| Rows in `ERROR` | Read `ERROR_MSG`. Typical causes are a value longer than the column, or a non-numeric value in an `xsd:decimal` field. |

## Regenerating after an XSD change

```
pip install lxml
python generator/xsd2ddl.py --xsd-dir schemas          # rewrites sql/10_*, sql/90_*, config/event-mapping.xml, docs/data-dictionary.md
python generator/gen_samples.py --xsd-dir schemas --out samples   # re-validates the XSDs and rebuilds the samples
```
For a table that already holds data, apply the difference with `ALTER TABLE … ADD`. Do not run the generated `CREATE TABLE` script again.

## What was and was not verified

The XSD→DDL generator, the XML→row mapping (all 6 events, single and batch, multi-value and sub-value), charset and RFH2 handling, and the loader's SQL parameter binding (recording JDBC mock) were tested, and the code compiles against your MQ 9.3.0.5 jar. **A real MQ queue manager and a real Oracle database were not available during development**, so the live MQ and Oracle round-trips are exercised for the first time on your `mqr22` host. That is why `check` and `browse` exist: use them first.
