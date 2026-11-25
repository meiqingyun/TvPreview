@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem ============ 启动（含外网访问隧道）============
rem 原理：通过 Windows 自带 ssh 连接 pinggy 免费隧道（无需注册），
rem       生成一个公网地址，手机在任何网络下都能访问本电脑。

where ssh >nul 2>nul
if errorlevel 1 (
  echo [警告] 未找到 ssh 命令，外网访问将不可用（不影响局域网功能）。
  echo         可在 Windows 设置-应用-可选功能 中安装 OpenSSH 客户端。
)

call "%~dp0一键启动.bat" --tunnel
