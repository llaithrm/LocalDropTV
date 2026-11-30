@echo off
rem Copy the latest LocalDrop web page (from the Windows project) into the Android app.
rem Run this after editing ..\localdrop.html, then commit and push to rebuild the APK.
copy /Y "%~dp0..\localdrop.html" "%~dp0app\src\main\assets\localdrop.html"
pause
