@echo off
rem usage: restore.bat <venue>          list the daily backups
rem        restore.bat <venue> <date>   bring back that day's database and users (stop the server first)
cd /d "%~dp0"
java -jar CrowdWatch.jar --restore %*
