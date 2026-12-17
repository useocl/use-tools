@echo off
rem re-use.cmd - Windows launcher for the USE language server and MCP server.
rem Same behaviour as the POSIX bin/re-use:
rem   re-use lsp [--stdio]   start the USE language server over stdio
rem   re-use mcp             start the USE MCP server over stdio
rem   re-use version         print the re-use version and embedded USE version
rem   re-use help            print this help
rem Exit codes: 0 ok; 2 unknown subcommand; 3 Java missing or older than 21.
rem Only protocol frames go to stdout for lsp/mcp; everything else to stderr.

setlocal EnableDelayedExpansion

rem ---- resolve directories (bin\ and its parent) ----
set "BIN_DIR=%~dp0"
rem strip trailing backslash
if "%BIN_DIR:~-1%"=="\" set "BIN_DIR=%BIN_DIR:~0,-1%"
for %%I in ("%BIN_DIR%\..") do set "ROOT_DIR=%%~fI"

rem ---- locate java ----
set "JAVA_BIN="
if defined RE_USE_JAVA (
    set "JAVA_BIN=%RE_USE_JAVA%"
) else if defined JAVA_HOME (
    if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
)
if not defined JAVA_BIN (
    where java >nul 2>&1
    if !errorlevel! equ 0 set "JAVA_BIN=java"
)

rem ---- dispatch ----
if "%~1"=="" goto :usage
set "SUB=%~1"
shift

if /i "%SUB%"=="lsp" (
    rem drop a leading --stdio
    if /i "%~1"=="--stdio" shift
    call :run_jar "use-lsp.jar"
    exit /b !errorlevel!
)
if /i "%SUB%"=="mcp" (
    call :run_jar "use-mcp-java.jar"
    exit /b !errorlevel!
)
if /i "%SUB%"=="version"   goto :version
if /i "%SUB%"=="--version" goto :version
if /i "%SUB%"=="-v"        goto :version
if /i "%SUB%"=="help"      goto :usage_ok
if /i "%SUB%"=="--help"    goto :usage_ok
if /i "%SUB%"=="-h"        goto :usage_ok

echo re-use: unknown subcommand '%SUB%'>&2
call :print_usage
exit /b 2

:run_jar
set "JAR_NAME=%~1"
call :require_java || exit /b 3
set "JAR="
if exist "%ROOT_DIR%\lib\%JAR_NAME%" set "JAR=%ROOT_DIR%\lib\%JAR_NAME%"
if not defined JAR if defined RE_USE_HOME if exist "%RE_USE_HOME%\lib\%JAR_NAME%" set "JAR=%RE_USE_HOME%\lib\%JAR_NAME%"
if not defined JAR (
    echo re-use: cannot find %JAR_NAME% under %ROOT_DIR%\lib or %%RE_USE_HOME%%\lib>&2
    exit /b 3
)
rem Collect the remaining arguments.
set "ARGS="
:collect_args
if "%~1"=="" goto :do_run
set "ARGS=!ARGS! %1"
shift
goto :collect_args
:do_run
"%JAVA_BIN%" -Djava.awt.headless=true -jar "%JAR%" !ARGS!
exit /b !errorlevel!

:require_java
if not defined JAVA_BIN (
    echo re-use: Java 21 or later is required ^(no java found; set RE_USE_JAVA or JAVA_HOME^)>&2
    exit /b 3
)
rem parse the major version from `java -version` (prints to stderr)
set "VER="
for /f "tokens=3" %%v in ('"%JAVA_BIN%" -version 2^>^&1 ^| findstr /i "version"') do (
    if not defined VER set "VER=%%~v"
)
if not defined VER (
    echo re-use: Java 21 or later is required ^(could not determine version of %JAVA_BIN%^)>&2
    exit /b 3
)
rem VER looks like 21.0.2 or 1.8.0_292
set "MAJOR="
for /f "tokens=1,2 delims=." %%a in ("%VER%") do (
    if "%%a"=="1" ( set "MAJOR=%%b" ) else ( set "MAJOR=%%a" )
)
if not defined MAJOR (
    echo re-use: Java 21 or later is required ^(could not parse version %VER%^)>&2
    exit /b 3
)
if %MAJOR% LSS 21 (
    echo re-use: Java 21 or later is required ^(found %MAJOR% at %JAVA_BIN%^)>&2
    exit /b 3
)
exit /b 0

:version
set "V=unknown"
set "U=unknown"
for %%f in ("%ROOT_DIR%\lib\re-use.properties" "%ROOT_DIR%\re-use.properties") do (
    if exist "%%~f" (
        for /f "usebackq tokens=1,2 delims==" %%k in ("%%~f") do (
            if "%%k"=="version" set "V=%%l"
            if "%%k"=="use.version" set "U=%%l"
        )
    )
)
echo re-use %V% ^(USE %U%^)
exit /b 0

:usage_ok
call :print_usage
exit /b 0

:usage
call :print_usage
exit /b 2

:print_usage
echo re-use - launcher for the USE language server and MCP server>&2
echo.>&2
echo Usage:>&2
echo   re-use lsp [--stdio]   start the USE language server (LSP over stdio)>&2
echo   re-use mcp             start the USE MCP server (MCP over stdio)>&2
echo   re-use version         print the re-use version and embedded USE version>&2
echo   re-use help            print this help>&2
exit /b 0
