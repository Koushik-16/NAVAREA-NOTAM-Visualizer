@echo off
rem Runs the Python bundled in .dev\python (Python 3.13 with Playwright), so the scripts work on a computer with no
rem Python and no network. For example:
rem   python.bat scripts\reingest-originals.py warning-files
rem   python.bat scripts\import-sources.py india        (needs the network: it reads the sources' websites)
rem The scripts' libraries are in .dev\python\Lib\site-packages. Playwright drives the Microsoft Edge already on
rem Windows, so no browser has to be downloaded.
"%~dp0.dev\python\python.exe" %*
