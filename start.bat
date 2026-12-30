@echo off
cd /d "%~dp0"
py -3 --version >nul 2>&1 && goto venv
echo Installing Python...
winget install -e --id Python.Python.3.12
echo Now close this window and run start.bat again.
goto end

:venv
if not exist .venv\Scripts\python.exe py -3 -m venv .venv
.venv\Scripts\python.exe -m pip install -q -r pc\requirements.txt || goto fail

powershell -NoProfile -Command "if (Get-CimInstance Win32_SoundDevice | Where-Object Name -like '*VB-Audio*') {exit 0} else {exit 1}" && goto run
echo VB-CABLE (free virtual mic by VB-Audio, donationware) is not installed.
choice /m "Download and install it now"
if errorlevel 2 goto run
powershell -NoProfile -Command "$ErrorActionPreference='Stop'; $z=\"$env:TEMP\vbcable.zip\"; $d=\"$env:TEMP\vbcable\"; Invoke-WebRequest https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack46.zip -OutFile $z -UseBasicParsing; Expand-Archive $z $d -Force; Start-Process \"$d\VBCABLE_Setup_x64.exe\" -Verb RunAs -Wait" || goto manual
echo.
echo In the installer click Install Driver. Then RESTART the PC, set your real speakers as the default output, then run start.bat again.
goto end

:manual
echo Automatic install failed. Install it from the page that opens, restart, and run this again.
start https://vb-audio.com/Cable/
goto end

:run
.venv\Scripts\python.exe pc\server.py && exit /b
:fail
echo Something went wrong. Copy the message above and send it for help.
:end
pause
