@echo off
rem Builds target\navnotam.war without a network, with the JDK installed on this computer (17 or newer:
rem NAVNOTAM_JAVA_HOME, JAVA_HOME or java on the PATH) and the libraries kept in .dev\m2repo.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build.ps1" %*
pause
