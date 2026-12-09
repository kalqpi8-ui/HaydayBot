@echo off
cd /d "%~dp0"
if exist bot.pid for /f %%p in (bot.pid) do taskkill /f /pid %%p
wmic process where "commandline like '%%hayday_bot.py%%' and name like 'python%%'" call terminate >nul 2>&1
del bot.pid 2>nul
timeout /t 2 >nul
