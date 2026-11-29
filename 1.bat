@echo off
REM ============================================================
REM  VpnM - refresh Servers.csv (the app's emergency server list)
REM
REM  The list lives at the REPOSITORY ROOT as Servers.csv and is produced by
REM  vpngate_collector.py (which delegates the 29-column schema to
REM  emergency_csv_publisher.py). Running this file REPLACES the existing
REM  Servers.csv, or creates it when missing.
REM
REM  Usage:
REM    1.bat                     refresh Servers.csv only (fast)
REM    1.bat --max-servers 400   same, with a different row cap
REM    1.bat --skip-health-check skip the TCP probe (faster, unverified)
REM    1.bat --api-only          API feed only (no HTML protocol columns)
REM    1.bat --full              also run the full analysis (JSON reports)
REM
REM  Nothing is committed or pushed here: review "git diff Servers.csv" and
REM  commit it yourself.
REM ============================================================
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0"

REM ---- 1. find a REAL Python 3 -----------------------------------------
REM "python" on PATH is often the Microsoft Store alias stub, which prints
REM "Python was not found ..." and exits 9009. Never trust the name alone:
REM every candidate must actually run "-c import sys" before it is used.
set "PY="
set "PYARGS="
set "HADARGS=%*"

call :try "py" "-3"
if not defined PY call :try "python" ""
if not defined PY call :scan

if not defined PY (
    echo.
    echo ERROR: no working Python 3 interpreter was found.
    echo.
    echo   Checked: the "py" launcher, "python" on PATH, and:
    echo     %%LOCALAPPDATA%%\Programs\Python\Python3*
    echo     %%ProgramFiles%%\Python3*
    echo     C:/Python3*
    echo     %%USERPROFILE%%\.workbuddy-ai\binaries\python\versions\*
    echo     %%USERPROFILE%%\.workbuddy-ai\binaries\python\envs\*\Scripts
    echo.
    echo   "python" on this machine is the Microsoft Store alias stub, which
    echo   is not a real interpreter. Install Python 3 from python.org ^(tick
    echo   "Add python.exe to PATH"^), or install the "py" launcher, then run
    echo   this file again.
    echo.
    if not defined HADARGS pause
    exit /b 1
)

echo Using: "%PY%" %PYARGS%

REM ---- 2. the collector needs requests + beautifulsoup4 ------------------
"%PY%" %PYARGS% -c "import requests, bs4" >nul 2>&1
if errorlevel 1 (
    echo.
    echo ERROR: this Python is missing the collector dependencies.
    echo   "%PY%" %PYARGS% -m pip install requests beautifulsoup4
    echo.
    if not defined HADARGS pause
    exit /b 1
)

REM ---- 3. arguments: default to the fast path, --full runs everything ----
set "MODE=--emergency-only"
set "PASSTHRU="
:parse
if "%~1"=="" goto run
if /i "%~1"=="--full" (
    set "MODE="
) else (
    set "PASSTHRU=!PASSTHRU! %1"
)
shift
goto parse

:run
for %%A in ("Servers.csv") do set "BEFORE=%%~tA"

echo Running: "%PY%" %PYARGS% vpngate_collector.py !MODE!!PASSTHRU!
echo.
"%PY%" %PYARGS% vpngate_collector.py !MODE!!PASSTHRU!
set "RC=%ERRORLEVEL%"
echo.
echo Exit code: %RC%

if not exist "Servers.csv" (
    echo ERROR: Servers.csv is missing and was not created.
    if "%RC%"=="0" set "RC=1"
    goto done
)

for %%A in ("Servers.csv") do (
    set "AFTER=%%~tA"
    set "SIZE=%%~zA"
)
echo Servers.csv: !SIZE! bytes, modified !AFTER!
if "%RC%"=="0" (
    if "!AFTER!"=="!BEFORE!" (
        echo WARNING: the run reported success but Servers.csv was not rewritten.
    ) else (
        echo OK: Servers.csv replaced.
    )
) else (
    echo Servers.csv was NOT replaced; the previous file is unchanged.
)

:done
if not defined HADARGS pause >nul
REM pause sets ERRORLEVEL=1 when stdin is redirected/at EOF; success must still
REM report 0 so a caller or a scheduled task can trust the exit code.
if "%RC%"=="0" exit /b 0
exit /b %RC%

REM ---- helpers ----------------------------------------------------------

:try
if defined PY exit /b 0
if "%~1"=="" exit /b 1
%~1 %~2 -c "import sys" >nul 2>&1
if errorlevel 1 exit /b 1
set "PY=%~1"
set "PYARGS=%~2"
exit /b 0

:scan
for /d %%D in ("%LOCALAPPDATA%\Programs\Python\Python3*") do if not defined PY call :probe "%%~fD\python.exe"
for /d %%D in ("%ProgramFiles%\Python3*") do if not defined PY call :probe "%%~fD\python.exe"
for /d %%D in ("C:/Python3*") do if not defined PY call :probe "%%~D\python.exe"
for /d %%D in ("%USERPROFILE%\.workbuddy-ai\binaries\python\versions\*") do if not defined PY call :probe "%%~fD\python.exe"
for /d %%D in ("%USERPROFILE%\.workbuddy-ai\binaries\python\envs\*") do if not defined PY call :probe "%%~fD\Scripts\python.exe"
exit /b 0

:probe
if defined PY exit /b 0
if not exist "%~1" exit /b 1
"%~1" -c "import sys" >nul 2>&1
if errorlevel 1 exit /b 1
set "PY=%~1"
set "PYARGS="
exit /b 0
