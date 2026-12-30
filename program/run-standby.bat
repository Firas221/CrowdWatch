@echo off
setlocal
rem usage: run-standby.bat <main-server-url> [venue] [port] [control-key] [scout-key]
rem Set the same CROWDWATCH_STANDBY_KEY and CROWDWATCH_WITNESS here and on the main server, and copy its crowdwatch-data\data.key here first.
rem HTTPS: set CROWDWATCH_HTTPS=1 before running (see the guide, section on the standby server)
rem Better than keys as arguments, which everybody on this computer can read: set CROWDWATCH_CONTROL_KEY and CROWDWATCH_SCOUT_KEY
cd /d "%~dp0"
call "%~dp0find-java.bat" java
if errorlevel 1 (pause & exit /b 1)
if "%~1"=="" (echo usage: run-standby.bat ^<main-server-url^> [venue] [port] [control-key] [scout-key] & exit /b 1)
set "VENUE=%~2"
if "%VENUE%"=="" set VENUE=airport
set PORT=%3
if "%PORT%"=="" set PORT=8080
set HTTPS=
if not "%CROWDWATCH_HTTPS%"=="" set HTTPS=--https
java -jar CrowdWatch.jar --standby "%VENUE%" %PORT% %1 %4 %5 %HTTPS%
