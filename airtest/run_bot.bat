@echo off
cd /d "%~dp0"
set "PYD=%LOCALAPPDATA%\Programs\Python\Python312"
set "PY=%PYD%\python.exe"
set "PYW=%PYD%\pythonw.exe"
if not exist "%PY%" set "PY=py"
if not exist "%PYW%" set "PYW=pyw"
"%PY%" -c "import airtest" 2>nul || "%PY%" -m pip install airtest
echo.> stop.flag
timeout /t 3 >nul
wmic process where "commandline like '%%bot_guard.py%%' and name like 'python%%'" call terminate >nul 2>&1
wmic process where "commandline like '%%hayday_bot.py%%' and name like 'python%%'" call terminate >nul 2>&1
del stop.flag 2>nul
"C:\LDPlayer\LDPlayer9\adb.exe" connect 127.0.0.1:5555
start "" "%PYW%" bot_guard.py
tasklist /v /fi "WINDOWTITLE eq HayDay Bot - LIVE LOG*" | find /i "LIVE LOG" >nul || start "HayDay Bot - LIVE LOG" show_log.bat
echo Bot started (auto-restart on). Log: bot_log.txt   Stop: stop_bot.bat
timeout /t 3 >nul
