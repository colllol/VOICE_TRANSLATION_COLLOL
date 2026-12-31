@echo off
rem Removes the LiveVoice Virtual Cables virtual cables (asks for administrator rights).
rem It also removes the LiveVoice Virtual Cables test certificates that install.cmd trusted.
rem Exit code: the script's, also when it ran in an elevated window of its own.
rem LIVEVOICE_NOPAUSE=1 skips the wait for a key (for scripts and terminals).
rem Administrator? fltmc only runs for one. "net session" was used before,
rem but it also fails for an administrator when the Server service is off,
rem and then this asked for rights again and again.
fltmc >nul 2>&1
if errorlevel 1 goto elevate
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0uninstall.ps1" %*
set "LIVEVOICE_RC=%errorlevel%"
echo.
if not defined LIVEVOICE_NOPAUSE pause
exit /b %LIVEVOICE_RC%

:elevate
rem Hand path and options over in variables, so quotes or apostrophes
rem in them can't break the PowerShell command. The elevated copy runs in a
rem window of its own; this one waits for it and returns its exit code. If
rem asking for rights fails (the prompt was cancelled), say so: the window
rem would close with the error unread.
set "LIVEVOICE_SELF=%~f0"
set "LIVEVOICE_ARGS=%*"
powershell -NoProfile -Command "$a = $env:LIVEVOICE_ARGS; try { $p = if ($a) { Start-Process -FilePath $env:LIVEVOICE_SELF -ArgumentList $a -Verb RunAs -Wait -PassThru } else { Start-Process -FilePath $env:LIVEVOICE_SELF -Verb RunAs -Wait -PassThru }; exit $p.ExitCode } catch { Write-Host 'Administrator rights are needed, and they were not given.'; exit 1 }"
set "LIVEVOICE_RC=%errorlevel%"
if %LIVEVOICE_RC% neq 0 if not defined LIVEVOICE_NOPAUSE pause
exit /b %LIVEVOICE_RC%
