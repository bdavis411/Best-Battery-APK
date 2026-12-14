@echo off
cd /d "%~dp0"
echo ========================================================
echo   BEST Battery Monitor v6.3 - Clean GitHub Uploader
echo ========================================================
if not exist "app\build.gradle.kts" (
    echo ERROR: app\build.gradle.kts not found in current folder.
    pause
    exit /b 1
)
if exist ".git" rmdir /s /q ".git"
git init -b main
git remote add origin https://github.com/bdavis411/best-battery.git
git add -A
git commit -m "Clean install BEST Battery Monitor v6.3"
git push -u origin main --force
echo.
echo ========================================================
echo   Upload finished! Open GitHub Actions or Releases:
echo   https://github.com/bdavis411/best-battery/releases
echo ========================================================
pause
