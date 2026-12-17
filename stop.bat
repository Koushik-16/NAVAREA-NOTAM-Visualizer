@echo off
rem Stops the application, then PostgreSQL and GeoServer.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\dev-stop.ps1"
echo Stopped.
pause
