@echo off
cd /d "%~dp0"
python -c "import airtest" 2>nul || pip install airtest
"C:\LDPlayer\LDPlayer9\adb.exe" connect 127.0.0.1:5555
python hayday_bot.air\hayday_bot.py
pause
