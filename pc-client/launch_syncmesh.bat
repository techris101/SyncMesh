@echo off
title SyncMesh PC Client
cd /d "%~dp0"

REM If SyncMesh Web UI is already running on localhost:8765, just open the browser!
powershell -NoProfile -Command "$c = New-Object System.Net.Sockets.TcpClient; try { $c.Connect('127.0.0.1', 8765); $c.Close(); exit 0 } catch { exit 1 }" >nul 2>&1
if %errorlevel%==0 (
    start "" "http://localhost:8765"
    exit /b 0
)

if not exist ".venv\Scripts\python.exe" (
    echo [SyncMesh] Virtual environment not found. Running setup.ps1 first...
    powershell -ExecutionPolicy Bypass -File "%~dp0setup.ps1"
    if errorlevel 1 (
        echo.
        echo [SyncMesh] Setup failed. Press any key to close.
        pause >nul
        exit /b 1
    )
)

echo ========================================================
echo   SyncMesh PC Client  ^|  http://localhost:8765
echo   Keep this window open while streaming audio.
echo   Close this window or press Ctrl+C to stop SyncMesh.
echo ========================================================
echo.
".venv\Scripts\python.exe" app.py --mode follow
if errorlevel 1 (
    echo.
    echo [SyncMesh] Exited with an error. Press any key to close.
    pause >nul
)
