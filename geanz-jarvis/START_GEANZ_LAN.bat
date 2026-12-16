@echo off
setlocal
title GEANZ Assistant - Secure LAN Bridge (Untuk Remote dari HP)
cd /d "%~dp0"
set "GEANZ_LAN_MODE=1"
if exist ".venv\Scripts\python.exe" (
  ".venv\Scripts\python.exe" run.py --lan --no-browser
) else (
  python run.py --lan --no-browser
)
pause
