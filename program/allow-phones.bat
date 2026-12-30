@echo off
rem Lets phones and other computers through the Windows firewall to the CrowdWatch server on this computer.
rem Without it they only say that the page cannot be opened, while everything works on this computer itself.
rem Run in a command prompt opened with "Run as administrator":   allow-phones.bat [port]     (8080 if left out)
rem Undo:   allow-phones.bat remove
setlocal
net session >nul 2>&1
if errorlevel 1 (echo Run this in a command prompt opened as administrator & exit /b 1)
rem an earlier rule goes first, so that there is only one, also after the port was changed
netsh advfirewall firewall delete rule name="CrowdWatch" >nul 2>&1
if /i "%~1"=="remove" (echo The firewall lets nobody through to CrowdWatch any more & exit /b 0)
set PORT=%~1
if "%PORT%"=="" set PORT=8080
netsh advfirewall firewall add rule name="CrowdWatch" dir=in action=allow protocol=TCP localport=%PORT% >nul
if errorlevel 1 (echo The firewall rule for port %PORT% could not be made & exit /b 1)
rem whoever pressed "Cancel" when Windows asked about Java has made a rule that keeps everybody out, and it wins over ours
powershell -NoProfile -NonInteractive -Command "Get-NetFirewallRule -Direction Inbound -Action Block -Enabled True -ErrorAction SilentlyContinue | ForEach-Object { $p = ($_ | Get-NetFirewallApplicationFilter).Program; if ($p -like '*\java*.exe') { try { $_ | Remove-NetFirewallRule -ErrorAction Stop; 'Removed the rule that blocked ' + $p } catch { 'COULD NOT REMOVE the rule that blocks ' + $p + ': it may still keep phones out' } } }" 2>nul
echo The firewall lets phones and other computers through to port %PORT% now
exit /b 0
