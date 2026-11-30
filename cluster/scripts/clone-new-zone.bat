@echo off
setlocal
if "%~2"=="" (
  echo Usage: clone-new-zone.bat zone-c 25568 [-DryRun]
  exit /b 1
)
where.exe pwsh.exe >nul 2>&1
if errorlevel 1 (
  echo [ERROR] PowerShell 7 is required for cloning. Install it or run this command from a shell with pwsh.exe on PATH.
  exit /b 1
)
pwsh.exe -NoProfile -File "%~dp0maintenance\clone-new-zone.ps1" -ZoneId "%~1" -Port "%~2" %3
exit /b %ERRORLEVEL%
