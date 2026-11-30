@echo off
setlocal
echo [Cluster] 1/4 Starting Infra (MariaDB + Redis)...
call "%~dp0start-infra.bat"
if errorlevel 1 goto :failed
echo [Cluster] 2/4 Starting Velocity Proxy (25565)...
start "EternalCourt-Proxy" "%ComSpec%" /d /c call "%~dp0start-proxy.bat"
if errorlevel 1 goto :failed
echo [Cluster] 3/4 Starting Zone-A (25566)...
start "EternalCourt-ZoneA" "%ComSpec%" /d /c call "%~dp0start-zone-a.bat"
if errorlevel 1 goto :failed
echo [Cluster] 4/4 Starting Zone-B (25567)...
start "EternalCourt-ZoneB" "%ComSpec%" /d /c call "%~dp0start-zone-b.bat"
if errorlevel 1 goto :failed
echo [Cluster] Launch commands sent. Wait for "Done" in all three server windows.
echo [Cluster] Client address: 127.0.0.1:25565
if /i not "%~1"=="--no-pause" pause
exit /b 0
:failed
set "START_ERROR=%ERRORLEVEL%"
echo [ERROR] Cluster startup stopped. See the error above or check the server windows.
if /i not "%~1"=="--no-pause" pause
exit /b %START_ERROR%
