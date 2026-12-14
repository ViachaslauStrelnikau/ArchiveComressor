@echo off
setlocal
pushd "%~dp0"
where pwsh.exe >nul 2>nul
if errorlevel 1 (
    echo PowerShell 7 was not found. Install PowerShell 7 and add pwsh.exe to PATH.
    popd
    exit /b 1
)
pwsh.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\build-local.ps1" -SkipTests -RequireVideo
set "build_result=%ERRORLEVEL%"
popd
if not "%build_result%"=="0" echo Build failed with exit code %build_result%.
exit /b %build_result%
