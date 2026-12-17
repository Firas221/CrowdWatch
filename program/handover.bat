@echo off
setlocal
rem usage: handover.bat <url-of-the-server-in-charge>
rem Set CROWDWATCH_STANDBY_KEY first. The server in charge pauses changes and its standby takes over with a last copy.
cd /d "%~dp0"
call "%~dp0find-java.bat" java
if errorlevel 1 exit /b 1
java -jar CrowdWatch.jar --handover %*
