@echo off
rem Installs the libraries the scripts need (Playwright and greenlet) into the Python installed on this computer,
rem from the wheel files in .dev\wheels, without a network. Only needed to run the scripts with that Python:
rem python.bat uses the Python bundled in .dev\python, which has them already.
rem The wheels in .dev\wheels are for Python 3.15 on 64-bit Windows.
setlocal
set "WHEELS=%~dp0..\.dev\wheels"
if not exist "%WHEELS%\*.whl" (
    echo No wheel files in %WHEELS%.
    exit /b 1
)
set "PY=python"
where py >nul 2>nul
if not errorlevel 1 set "PY=py -3"
%PY% --version
%PY% -m pip --version >nul 2>nul
if errorlevel 1 (
    echo Installing pip from Python's own copy ^(no network needed^)...
    %PY% -m ensurepip --upgrade
    if errorlevel 1 goto failed
)
%PY% -m pip install --no-index --find-links "%WHEELS%" playwright
if errorlevel 1 goto failed
echo.
echo Done: the scripts can now also run with this computer's Python.
exit /b 0
:failed
echo.
echo The libraries could not be installed. The wheels in .dev\wheels are for Python 3.15 ^(64-bit^); python.bat
echo runs the scripts with the bundled Python instead, which needs nothing installed.
exit /b 1
