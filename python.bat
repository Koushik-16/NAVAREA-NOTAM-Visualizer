@echo off
rem Runs the scripts with the Python bundled in .dev\python (Python 3.13 with Playwright), so they work on a computer
rem with no Python libraries and no network. For example:
rem   python.bat scripts\reingest-originals.py warning-files
rem   python.bat scripts\import-sources.py india        (needs the network: it reads the sources' websites)
rem The scripts' libraries are in .dev\python\Lib\site-packages. Playwright drives the Microsoft Edge already on
rem Windows, so no browser has to be downloaded.
rem Without .dev\python, the Python installed on this computer is used instead; give it the libraries once, offline,
rem with scripts\install-python-libs.bat.
if exist "%~dp0.dev\python\python.exe" (
    "%~dp0.dev\python\python.exe" %*
    exit /b
)
where py >nul 2>nul
if not errorlevel 1 (
    py -3 %*
    exit /b
)
python %*
