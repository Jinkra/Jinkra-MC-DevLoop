@echo off
rem 双击打开图形控制台，带参数时等同于 python tools\devloop.py 参数
chcp 65001 >nul
setlocal
set "PY="
py -3 -c "import sys; sys.exit(sys.version_info < (3, 9))" >nul 2>nul && set "PY=py -3"
if not defined PY python -c "import sys; sys.exit(sys.version_info < (3, 9))" >nul 2>nul && set "PY=python"
if not defined PY (
    echo 需要 Python 3.9 或更高版本。请从 https://www.python.org/downloads/ 安装，勾选 Add python.exe to PATH，然后重新运行。
    pause
    exit /b 1
)
%PY% "%~dp0tools\devloop.py" %*
set "CODE=%ERRORLEVEL%"
if "%~1"=="" pause
exit /b %CODE%
