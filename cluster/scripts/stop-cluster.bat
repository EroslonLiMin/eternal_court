@echo off
setlocal
echo First stop Zone-A and Zone-B with stop and Velocity with end.
call "%~dp0stop-infra.bat"
exit /b %ERRORLEVEL%
