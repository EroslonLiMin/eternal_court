@echo off
setlocal
cd /d "%~dp0..\servers\zone-b"
title EternalCourt Zone-B (25567)
set "JAVA_BIN=C:\Program Files\Java\jdk-21\bin\java.exe"
if not exist "%JAVA_BIN%" set "JAVA_BIN=java"
echo [Zone-B] Starting Purpur 1.20.1 on 127.0.0.1:25567...
"%JAVA_BIN%" -Xms2G -Xmx2G -XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200 -XX:+UnlockExperimentalVMOptions -XX:+DisableExplicitGC -XX:+AlwaysPreTouch -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40 -XX:G1HeapRegionSize=8M -XX:G1ReservePercent=20 -XX:G1HeapWastePercent=5 -XX:G1MixedGCCountTarget=4 -XX:InitiatingHeapOccupancyPercent=15 -XX:G1MixedGCLiveThresholdPercent=90 -XX:G1RSetUpdatingPauseTimePercent=5 -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem -XX:MaxTenuringThreshold=1 -Dorg.bukkit.plugin.java.LibraryLoader.centralURL=https://maven.aliyun.com/repository/public -Dfile.encoding=UTF-8 -jar purpur-1.20.1-2062.jar --nogui
pause
endlocal
