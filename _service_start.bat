@echo off
chcp 65001 >nul
cd /d "%~dp0"
setlocal EnableDelayedExpansion

rem === Online Viewer - Background startup script ===
rem Args: (none) = full start; --restart = only restart app.py

set "PY_DIR=%~dp0.venv\Scripts"
set "PY=%PY_DIR%\python.exe"
set "LOG_DIR=%~dp0logs"
set "LOG=%LOG_DIR%\service.log"
set "IS_RESTART=0"
if "%~1"=="--restart" set "IS_RESTART=1"

if not exist "%LOG_DIR%" mkdir "%LOG_DIR%"
if not exist "%PY%" (
    echo [%date% %time%] [START] venv missing, creating... >> "%LOG%"
    python -m venv .venv 2>>"%LOG%"
)
if not exist ".venv\.deps_ok" (
    echo [%date% %time%] [START] installing deps... >> "%LOG%"
    "%PY%" -m pip install -r requirements.txt -i https://pypi.tuna.tsinghua.edu.cn/simple --quiet 2>>"%LOG%"
    if errorlevel 1 ( "%PY%" -m pip install -r requirements.txt --quiet 2>>"%LOG%" )
    if not errorlevel 1 ( echo ok> .venv\.deps_ok )
)

echo [%date% %time%] [START] killing stale app.py... >> "%LOG%"
for /f "tokens=2 delims=," %%P in ('wmic process where "commandline like '%%online_viewer%%app.py%%'" get processid /format:csv 2^>nul ^| findstr /r "[0-9]"') do (
    taskkill /PID %%P /F >nul 2>nul
)
timeout /t 2 /nobreak >nul

echo [%date% %time%] [START] launching app.py ... >> "%LOG%"
start "" /b "%PY%" app.py >> "%LOG%" 2>&1
timeout /t 3 /nobreak >nul

set "RUNNING="
for /f %%P in ('wmic process where "commandline like '%%online_viewer%%app.py%%'" get processid /format:csv 2^>nul ^| findstr /r "[0-9]"') do set "RUNNING=1"
if defined RUNNING (
    echo [%date% %time%] [START] OK service up >> "%LOG%"
) else (
    echo [%date% %time%] [START] FAIL check logs >> "%LOG%"
)

if "!IS_RESTART!"=="0" (
    for /f "tokens=2 delims=," %%P in ('wmic process where "commandline like '%%_network_watcher.ps1%%'" get processid /format:csv 2^>nul ^| findstr /r "[0-9]"') do (
        taskkill /PID %%P /F >nul 2>nul
    )
    echo [%date% %time%] [START] launching network watcher... >> "%LOG%"
    start "" powershell.exe -NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File "%~dp0_network_watcher.ps1"
)
endlocal