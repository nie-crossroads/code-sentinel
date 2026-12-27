@echo off
setlocal
set "JAVA_EXE="
for %%J in (java.exe) do set "JAVA_EXE=%%~$PATH:J"
if not defined JAVA_EXE (
    echo CodeSentinel requires JDK 25 on PATH. 1>&2
    exit /b 2
)
if not exist "%~dp0codesentinel.jar" (
    echo Missing codesentinel.jar. Extract the entire distribution. 1>&2
    exit /b 2
)
"%JAVA_EXE%" -jar "%~dp0codesentinel.jar" %*
exit /b %errorlevel%
