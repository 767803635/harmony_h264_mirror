@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo Recording 10 seconds on device...
"%~dp0hdc.exe" shell screenrecord --time-limit 10 /data/local/tmp/demo.h264
echo Pulling file...
"%~dp0hdc.exe" file recv /data/local/tmp/demo.h264 demo.h264
echo Playing...
"%~dp0ffplay.exe" -f h264 demo.h264
pause
