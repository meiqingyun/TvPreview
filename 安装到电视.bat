@echo off
chcp 65001 >nul
title 安装媒体播放器TV到小米电视

set ANDROID_HOME=C:\Users\Administrator\AppData\Local\Android\Sdk
set ADB=%ANDROID_HOME%\platform-tools\adb.exe
set APK=%~dp0android_tv\app\build\outputs\apk\debug\app-debug.apk

echo ============================================
echo   媒体播放器TV - 一键安装到小米电视
echo ============================================
echo.

if not exist "%APK%" (
    echo [错误] 未找到 APK：%APK%
    echo 请先构建 APK。
    pause
    exit /b 1
)

echo [1/4] 检查已连接的设备...
"%ADB%" devices

echo.
echo 如果上面列表中没有你的电视，请输入电视的 IP 地址。
echo （电视：设置 - 关于 - 连点产品型号7次 - 账号与安全 - ADB调试 允许）
echo.
set /p TVIP=请输入电视 IP（直接回车跳过，使用已连接设备）:

if not "%TVIP%"=="" (
    echo.
    echo [2/4] 正在连接 %TVIP%:5555 ...
    "%ADB%" connect %TVIP%:5555
    timeout /t 2 >nul
)

echo.
echo [3/4] 安装 APK ...
"%ADB%" install -r "%APK%"

if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [失败] 安装未成功。常见原因：
    echo   - 电视 ADB 调试未开启或未选择“允许”
    echo   - 电视与电脑不在同一网络
    echo   - 尝试在电视弹出的授权框点“允许”
    echo.
    pause
    exit /b 1
)

echo.
echo [4/4] 启动应用 ...
"%ADB%" shell monkey -p com.player.tv -c android.intent.category.LAUNCHER 1 >nul 2>&1

echo.
echo ============================================
echo   安装完成！电视上已打开“媒体播放器TV”
echo   首次进入请填写：
echo     服务器地址：http://192.168.3.20:8000
echo     访问密码  ：m336699
echo ============================================
echo.
pause
