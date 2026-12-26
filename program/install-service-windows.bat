@echo off
rem Installs CrowdWatch as a task that starts when Windows starts (and restarts after a failure),
rem and lets phones and other computers through the Windows firewall to its port.
rem ROLE in service.conf says what this computer runs: the server, the standby or the witness.
rem Run in a command prompt opened with "Run as administrator":   install-service-windows.bat
rem Remove:   install-service-windows.bat remove
rem Settings: service.conf (ROLE, VENUE, PORT, MAIN_URL, CONTROL_KEY, SCOUT_KEY, CROWDWATCH_HTTPS and any other setting)
setlocal
cd /d "%~dp0"
net session >nul 2>&1
if errorlevel 1 (echo Run this in a command prompt opened as administrator & exit /b 1)
if /i "%1"=="remove" goto remove
call "%~dp0run-service.bat" --check
if errorlevel 1 exit /b 1
set PORT=8080
if exist service.conf for /f "usebackq eol=# tokens=1,* delims==" %%a in ("service.conf") do if /i "%%a"=="PORT" set "PORT=%%b"
call "%~dp0allow-phones.bat" %PORT%
rem the task runs run-service.bat, which reads service.conf and restarts the server if it stops
schtasks /create /tn CrowdWatch /tr "\"%~dp0run-service.bat\"" /sc onstart /ru SYSTEM /rl highest /f
if errorlevel 1 exit /b 1
schtasks /run /tn CrowdWatch
echo CrowdWatch starts with Windows now. Logs: crowdwatch-data\logs
exit /b 0

:remove
rem a server or standby saves and stops first (ending the task alone would stop it before it saves)
set ROLE=server
set VENUE=airport
if exist service.conf for /f "usebackq eol=# tokens=1,* delims==" %%a in ("service.conf") do if /i "%%a"=="ROLE" (set "ROLE=%%b") else if /i "%%a"=="VENUE" set "VENUE=%%b"
if /i not "%ROLE%"=="witness" call "%~dp0stop-server.bat" "%VENUE:"=%"
schtasks /end /tn CrowdWatch >nul 2>&1
schtasks /delete /tn CrowdWatch /f
call "%~dp0allow-phones.bat" remove
exit /b 0
