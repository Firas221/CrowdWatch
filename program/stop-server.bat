@echo off
rem Asks the running CrowdWatch server of a venue to save and stop (as Ctrl+C in its window does), and waits
rem until it has saved.
rem usage: stop-server.bat [venue code or .venue file] [--drill]      e.g. stop-server.bat airport
rem Use it instead of closing the window or ending the task: those stop the program before it can save.
setlocal
cd /d "%~dp0"
set "VENUE=%~1"
if "%VENUE%"=="" set VENUE=airport
rem a venue file: the server listens for the code in it
set "FILE=%VENUE%"
if /i "%FILE:~-6%"==".venue" for /f "usebackq tokens=1,* delims=: " %%a in ("%FILE%") do if /i "%%a"=="code" set "VENUE=%%b"
set "REQUEST=crowdwatch-data\stop-%VENUE%"
if /i "%~2"=="--drill" set "REQUEST=%REQUEST%-drill"
if not exist crowdwatch-data (echo No crowdwatch-data folder here: no server has run from this folder. & exit /b 1)
del "%REQUEST%.done" 2>nul
echo stop> "%REQUEST%"
echo Asked the %VENUE% server to save and stop...
rem the server looks every second and removes the request; after saving it writes REQUEST.done
for /l %%i in (1,1,60) do (
  if exist "%REQUEST%.done" (del "%REQUEST%.done" & echo Saved and stopped. & exit /b 0)
  ping -n 2 127.0.0.1 >nul
)
if exist "%REQUEST%" (
  del "%REQUEST%" 2>nul
  echo No %VENUE% server running from this folder answered within 60 seconds ^(nothing was changed^).
) else (
  echo The %VENUE% server took the request but has not finished saving after 60 seconds: see its log.
)
exit /b 1
