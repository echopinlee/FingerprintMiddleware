@echo off
chcp 65001 >nul
title ZKTeco 指纹中间件
echo ========================================
echo   ZKTeco 指纹本地中间件（单线程采集模式）
echo   服务地址: http://localhost:8800
echo ========================================
echo.

REM 检查Java环境
java -version >nul 2>&1
if %errorlevel% neq 0 (
    echo [错误] 未检测到Java环境，请安装JDK 8+
    pause
    exit /b 1
)

REM 检查文件是否存在
if not exist "target\fingerprint-middleware.jar" (
    echo [错误] 中间件JAR未编译，请先执行: mvn clean package -DskipTests
    pause
    exit /b 1
)
if not exist "src\main\resources\lib\ZKFingerReader.jar" (
    echo [错误] ZKFingerReader.jar 不存在
    pause
    exit /b 1
)

REM 启动中间件（使用-cp方式确保ZKFingerReader.jar被加载）
echo 正在启动中间件...
java -Dfile.encoding=UTF-8 -cp "target\fingerprint-middleware.jar;src\main\resources\lib\ZKFingerReader.jar" com.sein.lims.fingerprint.FingerprintMiddleware

pause