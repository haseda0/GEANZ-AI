@echo off
title GEANZ JARVIS LEVEL MAX
cd /d "%~dp0"
if exist ".venv\Scripts\python.exe" (
    ".venv\Scripts\python.exe" run.py
) else (
    python -m venv .venv
    ".venv\Scripts\pip.exe" install -r requirements.txt
    ".venv\Scripts\python.exe" run.py
)
pause
