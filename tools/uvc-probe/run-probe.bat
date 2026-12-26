@echo off
rem Opens the UVC control probe (uvc-probe.ps1 in this folder).
powershell -NoProfile -ExecutionPolicy Bypass -STA -File "%~dp0uvc-probe.ps1"
if errorlevel 1 pause
