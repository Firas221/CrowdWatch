@echo off
rem Compiles CrowdWatch and the JUnit 5 tests in testing\junit, then runs them: the Windows twin of run-junit.sh.
rem Reports: testing\build\junit-reports (XML) and the console. Extra arguments go to the JUnit launcher, for example
rem   run-junit.bat --include-classname crowdwatch.net.AccountsTest
rem Without a display (CI), set CROWDWATCH_FX_HEADLESS=1 and the desktop console tests draw into memory.
setlocal
cd /d "%~dp0"
call "%~dp0..\program\find-java.bat" javac
if errorlevel 1 exit /b 1
if exist build\main rmdir /s /q build\main
if exist build\suite rmdir /s /q build\suite
if exist build\test rmdir /s /q build\test
mkdir build\main build\suite build\test build\junit-reports 2>nul
set "CP=..\source\lib\*;..\program\lib\javafx\win\*"
dir /s /b ..\source\src\*.java > build\main-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "%CP%" -d build\main @build\main-sources.txt
if errorlevel 1 exit /b 1
rem the same resources as build.bat: venue files, web console, JavaFX style sheet
xcopy /e /i /q /y ..\source\src\crowdwatch\venues build\main\crowdwatch\venues > nul
xcopy /e /i /q /y ..\source\src\crowdwatch\net\web build\main\crowdwatch\net\web > nul
copy /y ..\source\src\crowdwatch\fx\*.css build\main\crowdwatch\fx\ > nul
dir /s /b ..\source\tests\*.java > build\suite-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "build\main;%CP%" -d build\suite @build\suite-sources.txt
if errorlevel 1 exit /b 1
dir /s /b junit\*.java > build\test-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "build\main;build\suite;lib\*;%CP%" -d build\test @build\test-sources.txt
if errorlevel 1 exit /b 1
rem the launcher's own -cp does not expand "*" as java's does: list the jars (Derby, JavaFX) one by one
setlocal enabledelayedexpansion
set "JARS="
for %%F in (..\source\lib\*.jar ..\program\lib\javafx\win\*.jar lib\openjfx-monocle-*.jar) do set "JARS=!JARS!;%%F"
setlocal disabledelayedexpansion
rem the tests get their own data folder (the desktop console tests open a venue database there)
if exist build\junit-data rmdir /s /q build\junit-data
rem the JUnit program opens network connections itself: its socket files go where CrowdWatch puts its own
rem (App.useSocketFolder); the programs it starts choose for themselves
set "SOCKETS="
if defined ProgramData set "SOCKETS=-Djdk.net.unixdomain.tmpdir=%ProgramData%\CrowdWatch\sockets"
if defined ProgramData if not exist "%ProgramData%\CrowdWatch\sockets" mkdir "%ProgramData%\CrowdWatch\sockets"
rem forward slashes: the class-path scan only matches these roots written this way
java -Dcrowdwatch.data=build/junit-data -Dsun.net.httpserver.nodelay=true -Dderby.stream.error.file=build/derby-junit.log %SOCKETS% ^
  -jar lib\junit-platform-console-standalone-1.11.3.jar execute ^
  -cp "build/main;build/suite;build/test%JARS%" --scan-classpath build/test --details=summary --disable-banner ^
  --reports-dir build\junit-reports %*
