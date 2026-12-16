@echo off
setlocal
set "VBS=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\GEANZ_Jarvis_Autostart.vbs"
if exist "%VBS%" (
    del /f /q "%VBS%"
    echo [OK] GEANZ Jarvis Autostart dihapus.
) else (
    echo [INFO] File autostart tidak ditemukan.
)
