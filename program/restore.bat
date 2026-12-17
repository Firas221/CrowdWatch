@echo off
setlocal
rem usage: restore.bat <venue>          list the daily backups
rem        restore.bat <venue> <date>   bring back that day's database and users (stop the server first)
cd /d "%~dp0"
call "%~dp0find-java.bat" java
if errorlevel 1 exit /b 1
java -jar CrowdWatch.jar --restore %*
