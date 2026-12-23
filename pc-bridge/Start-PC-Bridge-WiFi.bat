@echo off
title AnyVideo PC Bridge (Wi-Fi + USB)
echo Starting AnyVideo PC Bridge for Wi-Fi and USB...
python "%~dp0pc_bridge.py" --host 0.0.0.0
pause
