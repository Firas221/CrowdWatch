@echo off
setlocal
rem Starts the CrowdWatch desktop console (JavaFX). Usage: run.bat [venue code or .venue file]
cd /d "%~dp0"
call "%~dp0find-java.bat" java
if errorlevel 1 (pause & exit /b 1)
java --module-path lib\javafx\win --add-modules javafx.controls -cp "CrowdWatch.jar;lib/*" crowdwatch.fx.FxLauncher %*
rem if Java could not start (missing, or older than 21), keep the window open so the message can be read
if errorlevel 1 pause
