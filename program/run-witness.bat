@echo off
setlocal
rem usage: run-witness.bat [port]
rem Set CROWDWATCH_STANDBY_KEY first. Run on a third computer; set CROWDWATCH_WITNESS=http://<this-pc>:<port> on the main server and the standby.
cd /d "%~dp0"
call "%~dp0find-java.bat" java
if errorlevel 1 (pause & exit /b 1)
set PORT=%1
if "%PORT%"=="" set PORT=8090
java -jar CrowdWatch.jar --witness %PORT%
