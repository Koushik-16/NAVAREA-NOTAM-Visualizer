@echo off
rem Replaces every password of this installation with new random ones. Works without a network.
rem   PostgreSQL (postgres, navnotam, navnotam_gis) and GeoServer (admin). The new passwords are saved in
rem   secrets\passwords.json in this folder (and a copy in %USERPROFILE%\.navnotam\secrets).
rem The application is stopped while this runs; start it again with start.bat afterwards.
cd /d "%~dp0"
echo This gives PostgreSQL and GeoServer new random passwords. The application is stopped while it runs.
set /p ANSWER=Continue? (y/n)
if /i not "%ANSWER%"=="y" goto :end
set RESET=
set /p RESET=Also give an application account a one-time password at the next start? Type its name (for example admin), or press Enter for none:
if "%RESET%"=="" (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\change-passwords.ps1"
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\change-passwords.ps1" -ResetAdmin "%RESET%"
)
:end
echo.
pause
