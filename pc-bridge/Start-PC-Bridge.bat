@echo off
where pythonw >nul 2>nul
if %errorlevel%==0 (
    start "" pythonw "%~dp0pc_bridge_app.py"
) else (
    start "" python "%~dp0pc_bridge_app.py"
)
exit /b 0
