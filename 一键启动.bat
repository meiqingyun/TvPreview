@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem ============ 一键启动：手机扫码查看 PC 文件 ============

where python >nul 2>nul
if errorlevel 1 (
  echo [错误] 未找到 Python，请先安装 Python 3.9+ 并勾选 "Add to PATH"
  echo 下载地址: https://www.python.org/downloads/
  pause
  exit /b 1
)

if not exist ".venv\Scripts\python.exe" (
  echo [初始化] 首次运行，正在创建虚拟环境...
  python -m venv .venv
  if errorlevel 1 (
    echo [错误] 创建虚拟环境失败
    pause
    exit /b 1
  )
)

set PY=.venv\Scripts\python.exe

if not exist ".venv\.deps_ok" (
  echo [初始化] 正在安装依赖（首次约 1-2 分钟）...
  %PY% -m pip install -r requirements.txt -i https://pypi.tuna.tsinghua.edu.cn/simple --quiet
  if errorlevel 1 (
    %PY% -m pip install -r requirements.txt --quiet
  )
  if errorlevel 1 (
    echo [错误] 依赖安装失败，请检查网络后重试
    pause
    exit /b 1
  )
  echo ok> .venv\.deps_ok
)

echo [启动] 服务启动中，二维码将自动弹出，请用手机扫描...
%PY% app.py %*
pause
