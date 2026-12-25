@echo off
rem Started by the CrowdWatch task (install-service-windows.bat): reads service.conf and keeps the
rem server, the standby or the witness running, as ROLE says.
rem   run-service.bat --check   checks service.conf and shows what would start
setlocal
cd /d "%~dp0"
for /f "usebackq eol=# tokens=1,* delims==" %%a in ("service.conf") do set "%%a=%%b"
if "%ROLE%"=="" set ROLE=server
rem the path of a venue file may contain spaces; quotes around it do no harm
if defined VENUE set "VENUE=%VENUE:"=%"
if "%VENUE%"=="" set VENUE=airport
set HTTPS=
if not "%CROWDWATCH_HTTPS%"=="" set HTTPS=--https
if /i "%ROLE%"=="server" goto server
if /i "%ROLE%"=="standby" goto standby
if /i "%ROLE%"=="witness" goto witness
echo service.conf: ROLE must be server, standby or witness
exit /b 1

:server
if "%PORT%"=="" set PORT=8080
set ARGS=--server "%VENUE%" %PORT%
set "SHOW=--server %VENUE% %PORT%"
goto keys

:standby
if "%MAIN_URL%"=="" (echo service.conf: set MAIN_URL to the main server's address, e.g. http://192.168.1.10:8080& exit /b 1)
if "%CROWDWATCH_STANDBY_KEY%"=="" (echo service.conf: set CROWDWATCH_STANDBY_KEY, the same as on the main server& exit /b 1)
if "%PORT%"=="" set PORT=8080
set ARGS=--standby "%VENUE%" %PORT% %MAIN_URL%
set "SHOW=--standby %VENUE% %PORT% %MAIN_URL%"
goto keys

:witness
if "%CROWDWATCH_STANDBY_KEY%"=="" (echo service.conf: set CROWDWATCH_STANDBY_KEY, the same as on the main server and the standby& exit /b 1)
if "%PORT%"=="" set PORT=8090
set ARGS=--witness %PORT%
set SHOW=%ARGS%
goto run

:keys
rem through the environment, not as arguments: everybody on this computer can read a program's arguments
if not "%CONTROL_KEY%"=="" set "CROWDWATCH_CONTROL_KEY=%CONTROL_KEY%"
if not "%CONTROL_KEY%"=="" set "SHOW=%SHOW% [control-key]"
if not "%SCOUT_KEY%"=="" set "CROWDWATCH_SCOUT_KEY=%SCOUT_KEY%"
if not "%SCOUT_KEY%"=="" set "SHOW=%SHOW% [scout-key]"
if not "%HTTPS%"=="" set ARGS=%ARGS% %HTTPS%
if not "%HTTPS%"=="" set "SHOW=%SHOW% %HTTPS%"

:run
rem a Java 21 or newer, even if an older Java comes first on the PATH (also checked by --check)
call "%~dp0find-java.bat" java
if errorlevel 1 exit /b 1
if /i not "%~1"=="--check" goto again
rem not in brackets: a folder such as "Program Files (x86)" would close them
echo would start: java -jar CrowdWatch.jar %SHOW%
exit /b 0
:again
java -jar CrowdWatch.jar %ARGS%
rem stopped or failed: wait 10 seconds and start again (ping waits without a console, timeout needs one)
ping -n 11 127.0.0.1 >nul
goto again
