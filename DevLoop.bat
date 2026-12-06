@echo off
chcp 65001 >nul
title Jinkra MC DevLoop 控制台
cd /d "%~dp0"
where py >nul 2>nul && (py -3 tools\devloop_ui.py %*) || (python tools\devloop_ui.py %*)
pause
