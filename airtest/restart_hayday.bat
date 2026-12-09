@echo off
"C:\LDPlayer\LDPlayer9\adb.exe" connect 127.0.0.1:5555 >nul
"C:\LDPlayer\LDPlayer9\adb.exe" -s 127.0.0.1:5555 shell am force-stop com.supercell.hayday
timeout /t 2 >nul
"C:\LDPlayer\LDPlayer9\adb.exe" -s 127.0.0.1:5555 shell monkey -p com.supercell.hayday -c android.intent.category.LAUNCHER 1
echo Hay Day restarted.
timeout /t 3 >nul
