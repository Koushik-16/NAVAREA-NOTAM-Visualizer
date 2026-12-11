@echo off
rem Starts the NAVAREA / NOTAM Visualizer: PostgreSQL, GeoServer, the application, and a browser window.
rem Double-click this file. Keep the window open while you use the application; close it or press Ctrl+C to stop.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start.ps1"
echo.
echo The application has stopped. Run stop.bat to also stop PostgreSQL and GeoServer.
pause
