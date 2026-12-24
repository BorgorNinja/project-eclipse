@echo off
rem Project Eclipse - native launcher (Windows cmd).
rem
rem Preference order:
rem   1. gradlew.bat run                  (Gradle wrapper, if present)
rem   2. java -jar build\libs\*-all.jar   (fat jar, if already built)
rem   3. Explanatory error (no wrapper and no fat jar found)
rem
rem Usage: run-windows.bat [args...]   (args are forwarded to the game)

setlocal
cd /d "%~dp0"

rem 1) Gradle wrapper (preferred): "gradle run" already sets the working
rem    directory to the repo root and passes eclipse.repoRoot /
rem    eclipse.assetsDir (see build.gradle), so asset paths resolve.
if exist gradlew.bat goto run_gradle
goto after_gradle
:run_gradle
call gradlew.bat run %*
exit /b %ERRORLEVEL%
:after_gradle

rem 2) Fat-jar fallback: build\libs\*-all.jar (see "jar"/"fatJar" in
rem    build.gradle). The jar carries the host-platform LWJGL natives it
rem    was built with, so only use jars built on this OS/arch.
set "FATJAR="
for %%F in (build\libs\*-all.jar) do set "FATJAR=%%F"
if not defined FATJAR goto no_fatjar
if not exist "%FATJAR%" goto no_fatjar
echo run-windows.bat: gradlew.bat not found; launching fat jar: %FATJAR% 1>&2
where java >nul 2>nul
if not errorlevel 1 goto have_java
echo run-windows.bat: 'java' not found on PATH. Install JDK 21 ^(see native\README.md^). 1>&2
exit /b 1
:have_java
java "-Declipse.repoRoot=%~dp0.." "-Declipse.assetsDir=%~dp0..\assets" -jar "%FATJAR%" %*
exit /b %ERRORLEVEL%

:no_fatjar
rem 3) Fallback message: nothing runnable yet.
echo run-windows.bat: no Gradle wrapper ^(gradlew.bat^) and no fat jar ^(build\libs\*-all.jar^) found. 1>&2
echo. 1>&2
echo To build and run from source you need JDK 21, then either: 1>&2
echo. 1>&2
echo   rem If the wrapper is missing, generate it once with a system Gradle: 1>&2
echo   gradle wrapper 1>&2
echo   gradlew.bat run 1>&2
echo. 1>&2
echo   rem Or, once a wrapper exists: 1>&2
echo   gradlew.bat run 1>&2
echo. 1>&2
echo   rem Or build the runnable fat jar and launch it directly: 1>&2
echo   gradlew.bat jar 1>&2
echo   java -jar build\libs\project-eclipse-native-1.0.0-all.jar 1>&2
echo. 1>&2
echo See native\README.md for JDK 21 installation on Linux and Windows, 1>&2
echo asset paths, and packaging notes. 1>&2
exit /b 1
