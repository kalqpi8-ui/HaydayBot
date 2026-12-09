@echo off
cd /d "%~dp0"
echo.> stop.flag
timeout /t 4 >nul
wmic process where "commandline like '%%bot_guard.py%%' and name like 'python%%'" call terminate >nul 2>&1
wmic process where "commandline like '%%hayday_bot.py%%' and name like 'python%%'" call terminate >nul 2>&1
del bot.pid guard.pid 2>nul
echo Bot stopped.
timeout /t 2 >nul
