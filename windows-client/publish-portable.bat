@echo off
chcp 65001 >nul
cd /d "%~dp0"
title Build Portable Sharing Windows (v11)
set OUT_DIR=..\dist-windows-portable

echo ============================================================
echo  Building Self-Contained Portable SharingWindows.exe (x64)
echo ============================================================
taskkill /F /IM SharingWindows.exe >nul 2>&1
if exist "%OUT_DIR%" rmdir /s /q "%OUT_DIR%"

dotnet publish SharingWindows.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -o "%OUT_DIR%"
if errorlevel 1 (
    echo [ERROR] Publish failed!
    pause
    exit /b 1
)

mkdir "%OUT_DIR%\web_app" >nul 2>&1
xcopy /E /I /Y "..\web\dist\web_app\*" "%OUT_DIR%\web_app\" >nul
if exist "..\app\src\main\res\font\vazirmatn.ttf" (
    copy /Y "..\app\src\main\res\font\vazirmatn.ttf" "%OUT_DIR%\web_app\vazirmatn.ttf" >nul
)

echo.
echo ============================================================
echo  DONE! Portable folder is ready at:
echo  %CD%\..\dist-windows-portable
echo  Copy this folder to ANY Windows 10/11 PC and run SharingWindows.exe
echo  (No .NET installation required!)
echo ============================================================
explorer "%OUT_DIR%"
pause
