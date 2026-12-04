@echo off
chcp 65001 >nul
cd /d "%~dp0"
title Sharing Windows Host v14.1
rem Single-file modern UI: ..\web\dist\web_app\index.html
:run_server
taskkill /F /IM SharingWindows.exe >nul 2>&1
cls
echo Building Sharing Windows Host v14.1 (clean compile)...
dotnet build SharingWindows.csproj --no-incremental -nologo -v q
if errorlevel 1 (
    echo.
    echo [ERROR] Build failed! Check the error above.
    pause
    exit /b 1
)
cls
dotnet run --project SharingWindows.csproj --no-build -- %*
if %errorlevel%==42 (
    echo Port changed - restarting Sharing Windows Host...
    goto run_server
)
pause
