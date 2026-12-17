@echo off
setlocal
rem Starts the JavaFX desktop console (same as run). Usage: run-fx.bat [venue code or .venue file]
cd /d "%~dp0"
call "%~dp0find-java.bat" java
if errorlevel 1 (pause & exit /b 1)
java --module-path lib\javafx\win --add-modules javafx.controls -cp "CrowdWatch.jar;lib/*" crowdwatch.fx.FxLauncher %*
