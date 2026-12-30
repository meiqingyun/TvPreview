' ============================================================
'  Online Viewer - silent launcher
'  Double click this file to start the service in background.
'  Uses its own folder path, no hard-coded Chinese path needed.
' ============================================================
Option Explicit
Dim fso, sh, dir, ps
Set fso = CreateObject("Scripting.FileSystemObject")
Set sh = CreateObject("WScript.Shell")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
ps = dir & "\_service_start.ps1"
If Not fso.FileExists(ps) Then
    MsgBox "Cannot find _service_start.ps1 in: " & dir, 16, "Online Viewer"
    WScript.Quit 1
End If
' 0 = hidden window, False = do not wait
sh.Run "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File """ & ps & """", 0, False
