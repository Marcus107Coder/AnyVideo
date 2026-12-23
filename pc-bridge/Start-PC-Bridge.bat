@echo off
title AnyVideo PC Bridge (USB + Wi-Fi)
if exist "%~dp0AnyVideo-PC-Bridge.exe" (
    "%~dp0AnyVideo-PC-Bridge.exe" --host 0.0.0.0
) else (
    python "%~dp0pc_bridge.py" --host 0.0.0.0
)
pause
