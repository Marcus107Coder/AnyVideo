@echo off
title AnyVideo PC Bridge — Enable Auto-Start
if exist "%~dp0AnyVideo-PC-Bridge.exe" (
    "%~dp0AnyVideo-PC-Bridge.exe" --install-startup
    start "" "%~dp0AnyVideo-PC-Bridge.exe" --host 0.0.0.0 --tray
    echo AnyVideo PC Bridge is now running in your Windows System Tray and will auto-start at login.
) else (
    echo AnyVideo-PC-Bridge.exe not found in this folder.
)
pause