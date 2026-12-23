@echo off
title AnyVideo PC Bridge (USB)
if exist "%~dp0AnyVideo-PC-Bridge.exe" (
    "%~dp0AnyVideo-PC-Bridge.exe" --usb-only
) else (
    python "%~dp0pc_bridge.py"
)
pause
