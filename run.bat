@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo Starting Harmony HoKit-style socket mirror...
python mirror_h264.py --mode socket
pause
