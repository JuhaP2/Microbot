@echo off
rem Compiles source changes; a client started with Start-Microbot.bat swaps them in without a restart.
rem Watch client.log for "[HotSwap]". On JetBrains Runtime new methods, fields and lambdas reload too.
setlocal
cd /d "%~dp0"

set "JAVA_HOME="
for /d %%D in ("C:\Program Files\Eclipse Adoptium\jdk-17*") do set "JAVA_HOME=%%~fD"

call "%~dp0gradlew.bat" :client:compileJava --console=plain || (pause & exit /b 1)
echo.
echo Compiled. The running client reloads the changed classes within a few seconds.
timeout /t 3 >nul
