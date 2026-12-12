@echo off
setlocal
set "SCRIPT_DIR=%~dp0"
if exist "%SCRIPT_DIR%.venv-win\Scripts\pythonw.exe" (
    start "" "%SCRIPT_DIR%.venv-win\Scripts\pythonw.exe" "%SCRIPT_DIR%tray_app_win.py" --settings
) else (
    start "" pythonw "%SCRIPT_DIR%tray_app_win.py" --settings
)
