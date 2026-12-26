@echo off
setlocal
set "CLI_JAR=%~dp0sentinel-cli\target\codesentinel.jar"
if not exist "%CLI_JAR%" (
    echo CodeSentinel JAR missing. Run .\mvn-local.cmd clean verify. 1>&2
    exit /b 2
)
for %%J in (java.exe) do set "JAVA_EXE=%%~$PATH:J"
if not defined JAVA_EXE (
    echo CodeSentinel requires Java 25 on PATH. 1>&2
    exit /b 2
)
"%JAVA_EXE%" -jar "%CLI_JAR%" %*
exit /b %errorlevel%
