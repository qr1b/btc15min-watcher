@echo off
cd /d "%~dp0"
where py >nul 2>nul && (py orb_app.py) || (python orb_app.py)
pause
