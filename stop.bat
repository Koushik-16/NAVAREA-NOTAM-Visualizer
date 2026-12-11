@echo off
rem Stops the application, then PostgreSQL and GeoServer.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -Command "Get-CimInstance Win32_Process -Filter \"Name = 'java.exe'\" | Where-Object { $_.CommandLine -like '*navnotam.war*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\dev-stop.ps1"
echo Stopped.
pause
