@echo off
setlocal
cd /d "%~dp0"
"%~dp0runtime\python.exe" -B "%~dp0windows_setup_launcher.py" %*
endlocal
