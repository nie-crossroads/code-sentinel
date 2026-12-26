@echo off
setlocal
set "JAVA_HOME=E:\environment\Java\JDK\JDK25"
set "MAVEN_HOME=E:\buildTools\apache-maven-3.9.16"
set "LOCAL_REPO=E:\buildTools\MavenLocalStorage"
set "PATH=%JAVA_HOME%\bin;%MAVEN_HOME%\bin;%PATH%"
if not exist "%JAVA_HOME%\bin\javac.exe" exit /b 2
if not exist "%MAVEN_HOME%\bin\mvn.cmd" exit /b 2
if not exist "%LOCAL_REPO%\." exit /b 2
"%MAVEN_HOME%\bin\mvn.cmd" "-Dmaven.repo.local=%LOCAL_REPO%" %*
