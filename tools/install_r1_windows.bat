@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo Home Mate - Phicomm R1 One-Click Setup Wizard
echo.

where py >nul 2>&1
if %errorlevel%==0 (
  py -3 provision_r1.py --wizard
  goto :done
)

where python >nul 2>&1
if %errorlevel%==0 (
  python provision_r1.py --wizard
  goto :done
)

echo 未检测到 Python 3，请先前往 https://www.python.org/downloads/ 安装 Python 3（安装时勾选 Add Python to PATH）。

:done
echo.
pause
