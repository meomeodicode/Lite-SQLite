@echo off
rem Builds if needed, then opens the shell on app\database. Options: --demo, --plain
call "%~dp0gradlew.bat" -p "%~dp0." :app:installDist -q <nul || exit /b 1
pushd "%~dp0app"
call build\install\app\bin\app.bat %*
popd
