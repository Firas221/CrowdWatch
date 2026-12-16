@echo off
rem Puts a Java 21 or newer first on the PATH of the script that calls it. Looks on the PATH, then in
rem JAVA_HOME, then in the usual install folders. An older Java that comes first on the PATH (Java 8
rem often does) is passed over.
rem   call find-java.bat java    to run CrowdWatch (a JDK or a JRE will do)
rem   call find-java.bat javac   to build it (a JDK is needed)
rem Exit code 0 when found (CW_JAVA_HOME_BIN and CW_JAVA_VERSION are set), otherwise 1 with what to install.
set "CW_TOOL=%~1"
if "%CW_TOOL%"=="" set CW_TOOL=java
set CW_JAVA_HOME_BIN=
set CW_JAVA_VERSION=
set CW_OLD=
for /f "delims=" %%j in ('where %CW_TOOL% 2^>nul') do if not defined CW_JAVA_HOME_BIN call :try "%%~dpj."
if not defined CW_JAVA_HOME_BIN if defined JAVA_HOME call :try "%JAVA_HOME%\bin"
if defined CW_JAVA_HOME_BIN goto found
for /d %%d in ("%ProgramFiles%\Eclipse Adoptium\*" "%ProgramFiles%\Java\*" "%ProgramFiles%\Microsoft\*" "%ProgramFiles%\Zulu\*" "%ProgramFiles%\Amazon Corretto\*" "%ProgramFiles%\BellSoft\*" "%LOCALAPPDATA%\Programs\Eclipse Adoptium\*" "%USERPROFILE%\.jdks\*") do if not defined CW_JAVA_HOME_BIN call :try "%%~d\bin"
if not defined CW_JAVA_HOME_BIN goto notfound
:found
set "PATH=%CW_JAVA_HOME_BIN%;%PATH%"
exit /b 0

:notfound
if /i "%CW_TOOL%"=="javac" echo Building CrowdWatch needs a JDK 21 or newer, and none was found.
if /i not "%CW_TOOL%"=="javac" echo CrowdWatch needs Java 21 or newer, and none was found.
if defined CW_OLD echo Found only an older one: %CW_OLD%
echo Install Temurin 21 (a JDK) from https://adoptium.net and run this again; no need to remove the old Java.
exit /b 1

rem Accepts the folder %1 if its java.exe (and javac.exe when building) is version 21 or newer.
:try
if not exist "%~1\java.exe" exit /b 0
if /i "%CW_TOOL%"=="javac" if not exist "%~1\javac.exe" exit /b 0
set CW_V=
for /f "tokens=3" %%v in ('call "%~1\java.exe" -version 2^>^&1 ^| findstr /i /c:"version"') do if not defined CW_V set "CW_V=%%~v"
if not defined CW_V exit /b 0
set CW_M=
for /f "delims=.-+_" %%a in ("%CW_V%") do set "CW_M=%%a"
set /a CW_N=CW_M 2>nul
if not defined CW_N set CW_N=0
if %CW_N% GEQ 21 goto accept
if not defined CW_OLD set "CW_OLD=Java %CW_V% in %~1"
exit /b 0
:accept
set "CW_JAVA_HOME_BIN=%~1"
set "CW_JAVA_VERSION=%CW_V%"
exit /b 0
