@echo off
setlocal
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -File "%~dp0maintenance\stop-infra.ps1"
exit /b %ERRORLEVEL%
