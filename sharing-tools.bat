@echo off
chcp 65001 >nul
setlocal EnableExtensions
title SHARING - Unified Management, Runner ^& Android APK Tools
color 0b

:: Auto-detect repository root (works from either repo root or windows-client\ folder)
set "REPO_ROOT=%~dp0"
if "%REPO_ROOT:~-1%"=="\" set "REPO_ROOT=%REPO_ROOT:~0,-1%"
if not exist "%REPO_ROOT%\settings.gradle.kts" if not exist "%REPO_ROOT%\settings.gradle" goto CHECK_PARENT_ROOT
goto ROOT_READY

:CHECK_PARENT_ROOT
if exist "%REPO_ROOT%\..\settings.gradle.kts" for %%I in ("%REPO_ROOT%\..") do set "REPO_ROOT=%%~fI"
if exist "%REPO_ROOT%\..\settings.gradle" for %%I in ("%REPO_ROOT%\..") do set "REPO_ROOT=%%~fI"

:ROOT_READY
cd /d "%REPO_ROOT%"

:MAIN_MENU
cls
color 0b
title SHARING v11 - Unified Management, Runner ^& APK Tools
set "CUR_BRANCH=(not a git repo)"
if exist ".git" for /f "usebackq delims=" %%B in (`git branch --show-current 2^>nul`) do set "CUR_BRANCH=%%B"
echo ==============================================================================
echo                 SHARING v11 - Unified Tools ^& Build Runner
echo ==============================================================================
echo  Project Root : %REPO_ROOT%
echo  Git Branch   : %CUR_BRANCH%
echo  Windows Host : http://localhost:2999  ^|  HTTPS: https://^<LAN-IP^>:3000
echo ==============================================================================
echo.
echo  [1] Run Windows Host (v11)         (clean compile + HTTP/HTTPS + app window)
echo  [2] Build Portable Windows EXE     (standalone folder - no .NET needed on PC)
echo  [3] Android APK Build ^& Test       (Debug/Release APK, ADB install, Rust targets)
echo  [4] Git ^& GitHub Management        (Commit, Push, Pull, Branch, Remote, Stash)
echo  [5] Remove Legacy React/Bun Files  (keep unified v11 web\dist\web_app only)
echo  [6] Clean Build Artifacts          (Windows bin/obj, portable, Gradle build)
echo  [7] Open Settings ^& Certs Folder   (%%AppData%%\SharingWindows)
echo  [0] Exit
echo.
set "CHOICE="
set /p CHOICE="Please select an option (0-7): "

if "%CHOICE%"=="1" goto RUN_WINDOWS
if "%CHOICE%"=="2" goto BUILD_PORTABLE
if "%CHOICE%"=="3" goto APK_MENU
if "%CHOICE%"=="4" goto GIT_MENU
if "%CHOICE%"=="5" goto CLEAN_LEGACY_WEB
if "%CHOICE%"=="6" goto CLEAN_ALL
if "%CHOICE%"=="7" goto OPEN_APPDATA
if "%CHOICE%"=="0" goto EXIT_APP
goto MAIN_MENU

:: ============================================================================
:: [1] Run Windows Host (v11)
:: ============================================================================
:RUN_WINDOWS
cls
title SHARING v11 - Windows Host Runner
where dotnet >nul 2>nul
if errorlevel 1 (
    color 0c
    echo [ERROR] .NET 8 SDK is not installed or not in PATH!
    echo Download from: https://dotnet.microsoft.com/en-us/download/dotnet/8.0
    pause
    goto MAIN_MENU
)
call "%REPO_ROOT%\windows-client\build-windows.bat"
goto MAIN_MENU

:: ============================================================================
:: [2] Build Portable Windows EXE
:: ============================================================================
:BUILD_PORTABLE
cls
title SHARING v11 - Portable Windows EXE Builder
where dotnet >nul 2>nul
if errorlevel 1 (
    color 0c
    echo [ERROR] .NET 8 SDK is not installed or not in PATH!
    pause
    goto MAIN_MENU
)
call "%REPO_ROOT%\windows-client\publish-portable.bat"
goto MAIN_MENU

:: ============================================================================
:: [3] Android APK Build & Test Submenu
:: ============================================================================
:APK_MENU
cls
color 0b
title SHARING - Android APK Build ^& Test
echo ==============================================================================
echo                     SHARING - Android APK Build ^& Test
echo ==============================================================================
echo  Project Root : %REPO_ROOT%
echo ==============================================================================
echo.
echo  [1] Build Debug APK                (gradlew assembleDebug - fastest for test)
echo  [2] Build Release APK              (gradlew assembleRelease -x lintVitalRelease)
echo  [3] Install Debug APK via ADB      (install directly to USB-connected phone)
echo  [4] Install Rust Android Targets   (arm64, armv7, x86_64, x86 via rustup)
echo  [5] Refresh Web Asset Index        (python web\list_web_files.py)
echo  [6] List Connected ADB Devices     (adb devices)
echo  [7] Live Android App Logcat        (filter Sharing logs from phone)
echo  [8] Open APK Output Folder         (app\build\outputs\apk)
echo  [0] Back to Main Menu
echo.
set "ACHOICE="
set /p ACHOICE="Please select an option (0-8): "

if "%ACHOICE%"=="1" goto APK_DEBUG
if "%ACHOICE%"=="2" goto APK_RELEASE
if "%ACHOICE%"=="3" goto APK_INSTALL_ADB
if "%ACHOICE%"=="4" goto APK_RUST_TARGETS
if "%ACHOICE%"=="5" goto APK_WEB_INDEX
if "%ACHOICE%"=="6" goto APK_ADB_DEVICES
if "%ACHOICE%"=="7" goto APK_LOGCAT
if "%ACHOICE%"=="8" goto APK_OPEN_OUT
if "%ACHOICE%"=="0" goto MAIN_MENU
goto APK_MENU

:APK_DEBUG
cls
echo ==============================================================================
echo  Building Android Debug APK (with unified v11 Web UI)...
echo ==============================================================================
echo.
pushd "%REPO_ROOT%\web"
python list_web_files.py 2>nul
popd
if exist "%REPO_ROOT%\app\build\outputs\apk\debug" rmdir /s /q "%REPO_ROOT%\app\build\outputs\apk\debug"
call "%REPO_ROOT%\gradlew.bat" assembleDebug
if errorlevel 1 (
    color 0c
    echo.
    echo [ERROR] Debug APK build failed. Check errors above.
    pause
    goto APK_MENU
)
echo.
echo [SUCCESS] Debug APK built cleanly!
dir /b "%REPO_ROOT%\app\build\outputs\apk\debug\*.apk" 2>nul
if exist "%REPO_ROOT%\app\build\outputs\apk\debug" explorer "%REPO_ROOT%\app\build\outputs\apk\debug"
pause
goto APK_MENU

:APK_RELEASE
cls
echo ==============================================================================
echo  Building Android Release APK (skipping lintVitalRelease)...
echo ==============================================================================
echo.
pushd "%REPO_ROOT%\web"
python list_web_files.py 2>nul
popd
call "%REPO_ROOT%\gradlew.bat" assembleRelease -x lintVitalRelease
if errorlevel 1 (
    color 0c
    echo.
    echo [ERROR] Release APK build failed. Check errors above.
    pause
    goto APK_MENU
)
echo.
echo [SUCCESS] Release APK built cleanly!
dir /b "%REPO_ROOT%\app\build\outputs\apk\release\*.apk" 2>nul
if exist "%REPO_ROOT%\app\build\outputs\apk\release" explorer "%REPO_ROOT%\app\build\outputs\apk\release"
pause
goto APK_MENU

:APK_INSTALL_ADB
cls
echo ==============================================================================
echo  Installing Debug APK to Connected Android Device (ADB)
echo ==============================================================================
where adb >nul 2>nul
if errorlevel 1 (
    color 0c
    echo [ERROR] adb not found in PATH! Add Android Sdk\platform-tools to PATH.
    pause
    goto APK_MENU
)
adb devices
echo.
set "DBG_APK="
for /f "delims=" %%F in ('dir /b /s "%REPO_ROOT%\app\build\outputs\apk\debug\*.apk" 2^>nul') do set "DBG_APK=%%F"
if "%DBG_APK%"=="" (
    echo [WARN] No Debug APK found. Run option [1] Build Debug APK first.
    pause
    goto APK_MENU
)
echo Installing: %DBG_APK%
adb install -r "%DBG_APK%"
echo.
pause
goto APK_MENU

:APK_RUST_TARGETS
cls
echo ==============================================================================
echo  Installing All 4 Android Rust Targets (via rustup)
echo ==============================================================================
where rustup >nul 2>nul
if errorlevel 1 (
    color 0c
    echo [ERROR] rustup not found in PATH!
    pause
    goto APK_MENU
)
rustup target add --toolchain stable-x86_64-pc-windows-msvc thumbv7neon-linux-androideabi aarch64-linux-android x86_64-linux-android i686-linux-android
echo.
pause
goto APK_MENU

:APK_WEB_INDEX
cls
echo Refreshing Android web asset index (web\list_web_files.py)...
pushd "%REPO_ROOT%\web"
python list_web_files.py
popd
echo [DONE] Asset index updated.
pause
goto APK_MENU

:APK_ADB_DEVICES
cls
adb devices -l
echo.
pause
goto APK_MENU

:APK_LOGCAT
cls
echo Streaming Android logcat for Sharing (Press Ctrl+C to stop)...
adb logcat | findstr /i "Sharing WebServer WebRTC AndroidRuntime"
pause
goto APK_MENU

:APK_OPEN_OUT
if exist "%REPO_ROOT%\app\build\outputs\apk" (
    explorer "%REPO_ROOT%\app\build\outputs\apk"
) else (
    echo [INFO] APK output folder does not exist yet. Build an APK first.
    pause
)
goto APK_MENU

:: ============================================================================
:: [4] Git & GitHub Management Submenu
:: ============================================================================
:GIT_MENU
cls
title SHARING - Git ^& GitHub Management
color 0b
echo ==============================================================================
echo                      SHARING - Git ^& GitHub Management
echo ==============================================================================
set "CUR_BRANCH=(not a git repo)"
if exist ".git" for /f "usebackq delims=" %%B in (`git branch --show-current 2^>nul`) do set "CUR_BRANCH=%%B"
set "CUR_REMOTE=(not connected)"
if exist ".git" for /f "usebackq delims=" %%R in (`git remote get-url origin 2^>nul`) do set "CUR_REMOTE=%%R"
echo  Repo Root      : %REPO_ROOT%
echo  Current Branch : %CUR_BRANCH%
echo  Remote Origin  : %CUR_REMOTE%
echo ==============================================================================
echo.
echo  [1] Commit ^& Push Current Branch   (git add . + commit + push -u origin HEAD)
echo  [2] Pull Latest from GitHub        (git pull from remote)
echo  [3] Fetch Origin                   (git fetch origin)
echo  [4] Repository Status              (git status)
echo  [5] Diff Against origin/main       (git diff origin/main)
echo  [6] List Untracked Files           (git ls-files --others --exclude-standard)
echo  [7] Quick Full Inspection          (fetch + status + untracked files)
echo  [8] Create New Branch ^& Switch     (git checkout -b ^<name^> + optional push)
echo  [9] Switch Existing Branch         (list branches + git checkout)
echo  [10] Connect / Change GitHub Repo  (git init + set remote origin + verify)
echo  [11] Fetch All ^& Prune Remotes     (git fetch --all --prune)
echo  [12] View Recent Commit History    (git log -n 15 --oneline --graph)
echo  [13] Stash / Pop Local Changes     (save or restore uncommitted work)
echo  [0] Back to Main Menu
echo.
set "GCHOICE="
set /p GCHOICE="Please select an option (0-13): "

if "%GCHOICE%"=="1" goto RUN_GIT_PUSH
if "%GCHOICE%"=="2" goto RUN_GIT_PULL
if "%GCHOICE%"=="3" goto GIT_FETCH
if "%GCHOICE%"=="4" goto GIT_STATUS
if "%GCHOICE%"=="5" goto GIT_DIFF_ORIGIN
if "%GCHOICE%"=="6" goto GIT_UNTRACKED
if "%GCHOICE%"=="7" goto GIT_QUICK_INSPECT
if "%GCHOICE%"=="8" goto GIT_NEW_BRANCH
if "%GCHOICE%"=="9" goto GIT_SWITCH_BRANCH
if "%GCHOICE%"=="10" goto GIT_CONNECT_REMOTE
if "%GCHOICE%"=="11" goto GIT_FETCH_ALL
if "%GCHOICE%"=="12" goto GIT_LOG
if "%GCHOICE%"=="13" goto GIT_STASH
if "%GCHOICE%"=="0" goto MAIN_MENU
goto GIT_MENU

:RUN_GIT_PUSH
cls
echo ==============================================================================
echo  SHARING - Git Commit and Push to GitHub
echo ==============================================================================
echo.
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING

if exist ".git" goto GIT_READY
echo Initializing new Git repository on branch 'main'...
git init
git branch -M main
set "REMOTE_URL="
set /p REMOTE_URL="Enter GitHub repository URL (e.g. https://github.com/ebidevsharp/sharing.git): "
if not "%REMOTE_URL%"=="" git remote add origin "%REMOTE_URL%"

:GIT_READY
for /f "usebackq delims=" %%B in (`git branch --show-current 2^>nul`) do echo  Target Branch : %%B
echo.
echo [1/2] Current repository status:
git status -s
echo.
set "COMMIT_MSG="
set /p COMMIT_MSG="Enter commit message (press Enter for default): "
if "%COMMIT_MSG%"=="" set "COMMIT_MSG=feat: Sharing v11 unified web UI, HTTPS, guests & Windows host"

echo.
echo [2/2] Staging, committing, and pushing...
git rm -r --cached --ignore-unmatch dist-windows-portable windows-client/bin windows-client/obj app/build app/.cxx >nul 2>&1
git add .
git commit -m "%COMMIT_MSG%"
git push -u origin HEAD
echo.
echo [DONE] Git push step finished. Review output above.
pause
goto GIT_MENU

:RUN_GIT_PULL
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git pull --ff-only
if errorlevel 1 git pull
echo.
git log -n 3 --oneline
pause
goto GIT_MENU

:GIT_FETCH
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git fetch origin
echo [DONE] Fetch completed.
pause
goto GIT_MENU

:GIT_STATUS
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git status
pause
goto GIT_MENU

:GIT_DIFF_ORIGIN
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git --no-pager diff --stat origin/main
echo.
git --no-pager diff origin/main
pause
goto GIT_MENU

:GIT_UNTRACKED
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git ls-files --others --exclude-standard
pause
goto GIT_MENU

:GIT_QUICK_INSPECT
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git fetch origin
echo.
git status
echo.
git ls-files --others --exclude-standard
pause
goto GIT_MENU

:GIT_NEW_BRANCH
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git branch
echo.
set "NEW_BRANCH="
set /p NEW_BRANCH="Enter new branch name: "
if "%NEW_BRANCH%"=="" goto GIT_MENU
git checkout -b "%NEW_BRANCH%"
if errorlevel 1 ( pause & goto GIT_MENU )
set "PUSH_NOW="
set /p PUSH_NOW="Commit and push to '%NEW_BRANCH%' now? (Y/N): "
if /i "%PUSH_NOW%"=="Y" goto RUN_GIT_PUSH
pause
goto GIT_MENU

:GIT_SWITCH_BRANCH
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git branch -a
echo.
set "TARGET_BRANCH="
set /p TARGET_BRANCH="Enter branch name (Enter to cancel): "
if "%TARGET_BRANCH%"=="" goto GIT_MENU
git checkout "%TARGET_BRANCH%"
pause
goto GIT_MENU

:GIT_CONNECT_REMOTE
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" (
    git init
    git branch -M main
)
git remote -v
echo.
set "NEW_REMOTE_URL="
set /p NEW_REMOTE_URL="Enter GitHub repository URL: "
if "%NEW_REMOTE_URL%"=="" goto GIT_MENU
git remote get-url origin >nul 2>&1
if errorlevel 1 (
    git remote add origin "%NEW_REMOTE_URL%"
) else (
    git remote set-url origin "%NEW_REMOTE_URL%"
)
git ls-remote --heads origin
pause
goto GIT_MENU

:GIT_FETCH_ALL
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git fetch --all --prune
git branch -vv
pause
goto GIT_MENU

:GIT_LOG
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
git log -n 15 --oneline --graph --decorate
pause
goto GIT_MENU

:GIT_STASH
cls
where git >nul 2>nul
if errorlevel 1 goto GIT_MISSING
if not exist ".git" goto GIT_NOREPO
echo  [1] Stash current changes (git stash push -u)
echo  [2] Pop latest stash      (git stash pop)
echo  [3] List stashes          (git stash list)
echo  [0] Back
set "ST_CH="
set /p ST_CH="Select (0-3): "
if "%ST_CH%"=="1" git stash push -u
if "%ST_CH%"=="2" git stash pop
if "%ST_CH%"=="3" git stash list
if "%ST_CH%"=="0" goto GIT_MENU
pause
goto GIT_MENU

:GIT_MISSING
color 0c
echo [ERROR] Git is not installed or not in PATH!
pause
goto GIT_MENU

:GIT_NOREPO
color 0c
echo [ERROR] Not a Git repository yet. Use option [1] or [10] to initialize.
pause
goto GIT_MENU

:: ============================================================================
:: [5] Remove Legacy React/Bun/Parcel Files (Keep v11 web\dist\web_app!)
:: ============================================================================
:CLEAN_LEGACY_WEB
cls
color 0e
echo ==============================================================================
echo  Remove Legacy React / Bun / Parcel Files from web\
echo ==============================================================================
echo  This keeps web\dist\web_app\ (v11 UI), web\build.gradle.kts, and list_web_files.py
echo  and removes: web\src, web\node_modules, web\.parcel-cache,
echo               web\package.json, web\bun.lock, web\.parcelrc, web\tsconfig.json
echo ==============================================================================
echo.
set "CL_CONF="
set /p CL_CONF="Type CLEAN to remove legacy React files (Enter to cancel): "
if /i not "%CL_CONF%"=="CLEAN" goto MAIN_MENU
if exist "%REPO_ROOT%\web\src" rmdir /s /q "%REPO_ROOT%\web\src"
if exist "%REPO_ROOT%\web\node_modules" rmdir /s /q "%REPO_ROOT%\web\node_modules"
if exist "%REPO_ROOT%\web\.parcel-cache" rmdir /s /q "%REPO_ROOT%\web\.parcel-cache"
if exist "%REPO_ROOT%\web\package.json" del /f /q "%REPO_ROOT%\web\package.json"
if exist "%REPO_ROOT%\web\bun.lock" del /f /q "%REPO_ROOT%\web\bun.lock"
if exist "%REPO_ROOT%\web\.parcelrc" del /f /q "%REPO_ROOT%\web\.parcelrc"
if exist "%REPO_ROOT%\web\tsconfig.json" del /f /q "%REPO_ROOT%\web\tsconfig.json"
echo.
echo [OK] Legacy React/Bun files removed. Unified v11 UI preserved in web\dist\web_app\!
pause
goto MAIN_MENU

:: ============================================================================
:: [6] Clean Build Artifacts
:: ============================================================================
:CLEAN_ALL
cls
echo ==============================================================================
echo  Clean Build Artifacts (Windows bin/obj, Portable, Android build)
echo ==============================================================================
taskkill /F /IM SharingWindows.exe >nul 2>&1
if exist "%REPO_ROOT%\windows-client\bin" rmdir /s /q "%REPO_ROOT%\windows-client\bin"
if exist "%REPO_ROOT%\windows-client\obj" rmdir /s /q "%REPO_ROOT%\windows-client\obj"
if exist "%REPO_ROOT%\dist-windows-portable" rmdir /s /q "%REPO_ROOT%\dist-windows-portable"
set "CL_AND="
set /p CL_AND="Also clean Android Gradle build folders (app\build, app\.cxx)? (Y/N) [N]: "
if /i "%CL_AND%"=="Y" (
    if exist "%REPO_ROOT%\app\build" rmdir /s /q "%REPO_ROOT%\app\build"
    if exist "%REPO_ROOT%\app\.cxx" rmdir /s /q "%REPO_ROOT%\app\.cxx"
)
echo.
echo [DONE] Clean completed!
pause
goto MAIN_MENU

:: ============================================================================
:: [7] Open Settings & Certs Folder
:: ============================================================================
:OPEN_APPDATA
if not exist "%APPDATA%\SharingWindows" mkdir "%APPDATA%\SharingWindows"
explorer "%APPDATA%\SharingWindows"
goto MAIN_MENU

:EXIT_APP
endlocal
exit /b 0
