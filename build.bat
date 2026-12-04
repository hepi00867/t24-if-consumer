@echo off
REM Compiles src\ -> out\   (needs JDK 17 on PATH and lib\com.ibm.mq.jar)
setlocal
cd /d "%~dp0"
if not exist "lib\com.ibm.mq.jar" ( echo ERROR: lib\com.ibm.mq.jar not found - see lib\README.txt & exit /b 1 )
if exist out rmdir /s /q out
mkdir out
REM Relative wildcard, not a list of absolute paths: those break javac when the folder path contains a space.
javac --release 17 -encoding UTF-8 -cp "lib\com.ibm.mq.jar" -d out src\t24if\*.java
if errorlevel 1 ( echo BUILD FAILED & exit /b 1 )
echo Build OK
