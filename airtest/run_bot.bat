@echo off
cd /d "%~dp0"
set "PY=%LOCALAPPDATA%\Programs\Python\Python312\python.exe"
if not exist "%PY%" set "PY=py"
"%PY%" -c "import airtest" 2>nul || "%PY%" -m pip install airtest
"C:\LDPlayer\LDPlayer9\adb.exe" connect 127.0.0.1:5555
"%PY%" hayday_bot.air\hayday_bot.py
pause
