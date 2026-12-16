Set fso = CreateObject("Scripting.FileSystemObject")
Set WshShell = CreateObject("WScript.Shell")
baseDir = fso.GetParentFolderName(WScript.ScriptFullName)
userProfile = WshShell.ExpandEnvironmentStrings("%USERPROFILE%")
stopFlag = baseDir & "\data\watchdog.stop"
If fso.FileExists(stopFlag) Then
    On Error Resume Next
    fso.DeleteFile stopFlag, True
    On Error GoTo 0
End If
WshShell.CurrentDirectory = baseDir
WshShell.Run """" & baseDir & "\.venv\Scripts\pythonw.exe"" """ & baseDir & "\watchdog.py""", 0, False
hudPyw = baseDir & "\.venv\Scripts\pythonw.exe"
localPy = baseDir & "\.venv\Scripts\python.exe"
ufoPyw = userProfile & "\Downloads\GEANZUFO3\UFO-main\.venv\Scripts\pythonw.exe"
rcHud = WshShell.Run("""" & localPy & """ -c ""import PySide6, openwakeword, vosk, sounddevice, silero_vad""", 0, True)
If rcHud <> 0 And fso.FileExists(ufoPyw) Then
    hudPyw = ufoPyw
End If
WScript.Sleep 1200
WshShell.Run """" & hudPyw & """ """ & baseDir & "\desktop_hud.py"" SHOW", 0, False
