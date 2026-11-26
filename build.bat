@echo off
REM Compiles src\ -> out\   (needs JDK 17 on PATH and lib\com.ibm.mq.jar)
setlocal
cd /d "%~dp0"
if not exist "lib\com.ibm.mq.jar" ( echo ERROR: lib\com.ibm.mq.jar not found - see lib\README.txt & exit /b 1 )
if exist out rmdir /s /q out
mkdir out
dir /s /b src\*.java > sources.txt
javac --release 17 -encoding UTF-8 -cp "lib\com.ibm.mq.jar" -d out @sources.txt
if errorlevel 1 ( echo BUILD FAILED & del sources.txt & exit /b 1 )
del sources.txt
echo Build OK
