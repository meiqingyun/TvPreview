@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem ============================================================
rem  在线查看播放器 - 网络切换后重启脚本
rem  用途：被网络监听脚本调用，或手动触发
rem  逻辑：以 --restart 模式调用 _service_start.bat，
rem        只重启 app.py 而不重复拉起网络监听
rem ============================================================

call "%~dp0_service_start.bat" --restart
