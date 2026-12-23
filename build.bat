@echo off
rem Builds program\CrowdWatch.jar from source\src and runs the automatic tests (source\tests), which get a jar of
rem their own: the program holds no test code.
rem Needs a JDK 21 or newer; program\find-java.bat finds one even if an older Java is first on the PATH.
rem   build.bat              build and test
rem   build.bat --no-tests   build only
setlocal
cd /d "%~dp0"
rem started by a double-click: keep the window open at the end so the result can be read
set KEEPOPEN=
echo %cmdcmdline% | find /i "%~f0" >nul && set KEEPOPEN=1
rem a Java 21 JDK, even when an older Java (often Java 8) comes first on the PATH
call program\find-java.bat javac
if errorlevel 1 goto failed
echo Using Java %CW_JAVA_VERSION% from %CW_JAVA_HOME_BIN%
set OUT=build\classes
set TOUT=build\test-classes
if exist "%OUT%" rmdir /s /q "%OUT%"
if exist "%TOUT%" rmdir /s /q "%TOUT%"
mkdir "%OUT%"
mkdir "%TOUT%"
echo Compiling...
dir /s /b source\src\*.java > build\sources.txt
rem classes stay Java 17 so an older Java gets a clear message from App.requireJava instead of a class-version error
javac --release 17 -encoding UTF-8 -Xlint:-options -cp "source\lib\*;program\lib\javafx\win\*" -d "%OUT%" @build\sources.txt
if errorlevel 1 goto failed
xcopy /e /i /q /y source\src\crowdwatch\venues "%OUT%\crowdwatch\venues" > nul
xcopy /e /i /q /y source\src\crowdwatch\net\web "%OUT%\crowdwatch\net\web" > nul
copy /y source\src\crowdwatch\fx\*.css "%OUT%\crowdwatch\fx\" > nul
(
echo Manifest-Version: 1.0
echo Main-Class: crowdwatch.gui.App
echo Class-Path: lib/derby-10.17.1.0.jar lib/derbyshared-10.17.1.0.jar lib/derbytools-10.17.1.0.jar
) > build\manifest.txt
jar cfm program\CrowdWatch.jar build\manifest.txt -C "%OUT%" crowdwatch
if errorlevel 1 goto failed
dir /s /b source\tests\*.java > build\test-sources.txt
javac --release 17 -encoding UTF-8 -Xlint:-options -cp "%OUT%;source\lib\*" -d "%TOUT%" @build\test-sources.txt
if errorlevel 1 goto failed
jar cf program\CrowdWatch-tests.jar -C "%TOUT%" crowdwatch
if errorlevel 1 goto failed
echo Built program\CrowdWatch.jar and program\CrowdWatch-tests.jar
if "%1"=="--no-tests" goto end
echo Running the tests...
pushd program
java -cp "CrowdWatch.jar;CrowdWatch-tests.jar;lib\*" crowdwatch.test.TestRunner > ..\build\test-output.txt 2>&1
if errorlevel 1 (popd & echo TESTS FAILED - full output in build\test-output.txt & goto failed)
popd
powershell -NoProfile -Command "Get-Content build\test-output.txt -Tail 1"
goto end
:failed
echo BUILD FAILED
if defined KEEPOPEN pause
exit /b 1
:end
echo.
echo To open CrowdWatch: program\run.bat (desktop console) or program\run-server.bat (server and web console)
if defined KEEPOPEN pause
endlocal
