@echo off
set "APP_DIR=%~dp0"
set "APP_DIR=%APP_DIR:~0,-1%"
net session >nul 2>&1
if %errorlevel% neq 0 (
    powershell -NoProfile -Command "Start-Process -FilePath '%APP_DIR%\START_JARVIS.bat' -Verb RunAs"
    exit /b
)
call "%APP_DIR%\START_JARVIS.bat"
