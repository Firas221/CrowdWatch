@echo off
setlocal
cd /d "%~dp0"
call "%~dp0find-java.bat" java
if errorlevel 1 (pause & exit /b 1)
java -cp "CrowdWatch.jar;CrowdWatch-tests.jar;lib/*" crowdwatch.test.TestRunner
pause
