@echo off
setlocal
cd /d "%~dp0..\proxy"
title EternalCourt Velocity Proxy (25565)
set "JAVA_BIN=C:\Program Files\Java\jdk-21\bin\java.exe"
if not exist "%JAVA_BIN%" set "JAVA_BIN=java"
echo [Proxy] Starting Velocity 3.3.0 on port 25565...
"%JAVA_BIN%" -Xms256M -Xmx512M -XX:+UseG1GC -XX:G1HeapRegionSize=4M -XX:+UnlockExperimentalVMOptions -XX:+ParallelRefProcEnabled -XX:+AlwaysPreTouch -Dfile.encoding=UTF-8 -jar velocity.jar
pause
endlocal
