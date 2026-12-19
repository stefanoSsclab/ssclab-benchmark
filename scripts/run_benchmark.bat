@echo off
setlocal enabledelayedexpansion

cd /d "%~dp0.."

if not defined JAVA_HOME (
    if exist "C:\java\jdk-22.0.2\bin\java.exe" (
        set "JAVA_HOME=C:\java\jdk-22.0.2"
    )
)
if defined JAVA_HOME set "PATH=%JAVA_HOME%\bin;%PATH%"

where java >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Java 22+ not found. Set JAVA_HOME to a JDK 22+ installation.
    exit /b 1
)

echo ============================================================================
echo  Building ssclab-benchmark and resolving Maven classpath (SSC-LP 5.1.4 vs ojAlgo 58.2.0)...
echo ============================================================================
call mvn -q compile dependency:build-classpath -Dmdep.outputFile=target\bench-cp.txt
if errorlevel 1 (
    echo [ERROR] Maven build failed.
    if "%~1"=="" pause
    exit /b 1
)

set /p DEPS_CP=<target\bench-cp.txt
set "FULL_CP=target\classes;%DEPS_CP%"

echo.
java -Xmx512m -cp "%FULL_CP%" org.ssclab.benchmark.MiplibBenchmarkRunner ^
    --dir=resource\bench_104 ^
    --timeoutSec=300 ^
    --threads=8 ^
    --xmx=8g ^
    --warmup=true ^
    --out=results\miplib_ssc_vs_ojalgo.csv ^
    %*

set "EXIT_CODE=%ERRORLEVEL%"
echo.
if "%~1"=="" pause
exit /b %EXIT_CODE%
