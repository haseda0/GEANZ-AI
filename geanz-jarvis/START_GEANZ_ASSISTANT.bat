@echo off
setlocal
set "ROOT=%~dp0"
if exist "%ROOT%data\watchdog.stop" del /f /q "%ROOT%data\watchdog.stop" >nul 2>&1
set "JARVIS_PYW=%ROOT%.venv\Scripts\pythonw.exe"
set "JARVIS_PY=%ROOT%.venv\Scripts\python.exe"
set "HUD_PYW="

if exist "%JARVIS_PY%" (
  "%JARVIS_PY%" -c "import PySide6, openwakeword, vosk, sounddevice, silero_vad" >nul 2>&1
  if not errorlevel 1 set "HUD_PYW=%JARVIS_PYW%"
)
if not defined HUD_PYW if exist "%USERPROFILE%\Downloads\GEANZUFO3\UFO-main\.venv\Scripts\pythonw.exe" (
  set "HUD_PYW=%USERPROFILE%\Downloads\GEANZUFO3\UFO-main\.venv\Scripts\pythonw.exe"
)
if not defined HUD_PYW set "HUD_PYW=%JARVIS_PYW%"

if exist "%JARVIS_PYW%" (
  start "" /B "%JARVIS_PYW%" "%ROOT%watchdog.py"
)
timeout /t 2 /nobreak >nul
if exist "%HUD_PYW%" (
  start "" /B "%HUD_PYW%" "%ROOT%desktop_hud.py"
)
endlocal
