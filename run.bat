@echo off
REM Usage: run.bat <dbcheck|check|browse|receive|process|all|adapter|route-dryrun [save] [last N | id ...]|outbox-retry id ...
REM                |stub-webhook [port=8099] [codes=200] [delay=0] [errors=0]|parse file.xml|selftest>
REM Passwords are read from environment variables (set them in this cmd window first):
REM    set T24IF_DB_PASSWORD=...        set T24IF_MQ_PASSWORD=...   (only if the channel needs MQ auth)
REM    set T24IF_WEBHOOK_TOKEN=...      (only once a listener needs the shared-secret header, adapter.auth.header)
setlocal enabledelayedexpansion
cd /d "%~dp0"
if not exist "out\t24if\Main.class" ( call build.bat || exit /b 1 )

REM Deliberately NOT lib\* : the lib folder also holds old MQ 5.3/6.0 jars that conflict with MQ 9.3.
set "CP=out;lib\com.ibm.mq.jar;lib\bcprov-jdk15to18.jar;lib\bcpkix-jdk15to18.jar;lib\bcutil-jdk15to18.jar;lib\org.json.jar"
set "HAVE_OJDBC="
for %%J in (lib\ojdbc*.jar) do ( set "CP=!CP!;%%J" & set "HAVE_OJDBC=1" )
if not defined HAVE_OJDBC echo WARNING: no lib\ojdbc8.jar found - database modes will fail ^(see lib\README.txt^)

java -Xmx512m -cp "!CP!" t24if.Main %*
exit /b %errorlevel%
