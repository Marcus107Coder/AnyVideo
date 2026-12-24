@echo off
python -c "import sys; sys.path.insert(0, r'%~dp0'); import pc_bridge; pc_bridge.enable_startup(r'%~dp0pc_bridge_app.py')"
where pythonw >nul 2>nul
if %errorlevel%==0 (
    start "" pythonw "%~dp0pc_bridge_app.py" --tray
) else (
    start "" python "%~dp0pc_bridge_app.py" --tray
)
exit /b 0
