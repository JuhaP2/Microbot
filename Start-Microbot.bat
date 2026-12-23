@echo off
rem Builds with JDK 17 and starts the Microbot client (on JetBrains Runtime when installed).
setlocal EnableDelayedExpansion
cd /d "%~dp0"

set "JAVA_HOME="
for /d %%D in ("C:\Program Files\Eclipse Adoptium\jdk-17*") do set "JAVA_HOME=%%~fD"
if not defined JAVA_HOME (
	echo JDK 17 not found. Install it: winget install EclipseAdoptium.Temurin.17.JDK
	pause
	exit /b 1
)

rem Rebuild on every start so source changes are picked up; unchanged sources take seconds.
echo Building Microbot, this takes a few minutes the first time...
call "%~dp0gradlew.bat" :client:assemble || (pause & exit /b 1)

set "JAR="
for %%F in ("runelite-client\build\libs\client-*-shaded.jar") do set "JAR=%%~fF"
if not defined JAR (
	echo Built client jar not found.
	pause
	exit /b 1
)

rem Run a private copy: the JVM reads classes from its jar lazily, so a rebuild that rewrites
rem build\libs underneath a running client freezes or crashes it. Copies still in use stay locked.
set "RUN_DIR=runelite-client\build\run"
if not exist "%RUN_DIR%" mkdir "%RUN_DIR%"
del /q "%RUN_DIR%\microbot-*.jar" >nul 2>&1
set "RUN_JAR=%RUN_DIR%\microbot-%RANDOM%%RANDOM%.jar"
copy /y "%JAR%" "%RUN_JAR%" >nul || (pause & exit /b 1)

rem Hot reload: after Reload-Microbot.bat (gradlew :client:compileJava) changed classes are swapped
rem into the running client. JetBrains Runtime also reloads new methods, fields and lambdas; a stock
rem JDK only method bodies. Disable with --no-hotswap.
set "RUN_JAVA=%JAVA_HOME%\bin\javaw.exe"
set "AGENT=-javaagent:%RUN_JAR%=%CD%\runelite-client\build\classes\java\main"
if exist "%USERPROFILE%\.jdks\jbr-21\bin\javaw.exe" (
	set "RUN_JAVA=%USERPROFILE%\.jdks\jbr-21\bin\javaw.exe"
	set "AGENT=-XX:+AllowEnhancedClassRedefinition !AGENT!"
)
set "ARGS="
for %%A in (%*) do (
	if /i "%%~A"=="--no-hotswap" (set "AGENT=") else set ARGS=!ARGS! %%A
)

rem The client offers a Jagex account login itself when no valid session is saved.
rem Pass --jagex-login to switch account: Start-Microbot.bat --jagex-login
start "Microbot" "%RUN_JAVA%" %AGENT% -jar "%RUN_JAR%" %ARGS%
