@echo off
setlocal
set "JARVIS_DIR=%~dp0"
if "%JARVIS_DIR:~-1%"=="\" set "JARVIS_DIR=%JARVIS_DIR:~0,-1%"
set "PYW=%JARVIS_DIR%\.venv\Scripts\pythonw.exe"
if not exist "%PYW%" set "PYW=pythonw.exe"
set "VBS=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\GEANZ_Jarvis_Autostart.vbs"

> "%VBS%" echo Set WshShell = CreateObject("WScript.Shell")
>> "%VBS%" echo WshShell.CurrentDirectory = "%JARVIS_DIR%"
>> "%VBS%" echo WshShell.Run """%PYW%"" ""%JARVIS_DIR%\watchdog.py""", 0, False

echo [OK] GEANZ Jarvis Autostart dipasang di:
echo %VBS%
