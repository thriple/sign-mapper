@echo off
rem Writes the saved firmware back to the endoscope (restore.ps1 in this folder). Asks before writing.
powershell -NoProfile -ExecutionPolicy Bypass -STA -File "%~dp0restore.ps1"
pause
