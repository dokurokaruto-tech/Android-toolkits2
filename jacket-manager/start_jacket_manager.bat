@echo off
chcp 65001 >nul
cd /d "%~dp0"

echo Starting LunarTune Jacket Manager...
start "" http://127.0.0.1:8765/

where python >nul 2>&1
if %errorlevel%==0 (
    python jacket_matcher.py %*
) else (
    py -3 jacket_matcher.py %*
)

if %errorlevel% neq 0 (
    echo.
    echo Failed to start Jacket Manager. Check Python / pillow / mutagen installation.
    pause
)
