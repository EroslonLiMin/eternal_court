@echo off
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -File "%~dp0maintenance\start-infra.ps1"
exit /b %ERRORLEVEL%
