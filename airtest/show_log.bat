@echo off
title HayDay Bot - LIVE LOG
cd /d "%~dp0"
if not exist bot_log.txt echo.> bot_log.txt
powershell -NoProfile -Command "$Host.UI.RawUI.WindowTitle='HayDay Bot - LIVE LOG'; Get-Content -Path 'bot_log.txt' -Tail 40 -Wait"
