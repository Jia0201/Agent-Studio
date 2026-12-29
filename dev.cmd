@echo off
setlocal
cd /d "%~dp0"
set "ACTION=%~1"
if not defined ACTION set "ACTION=start"
for %%A in (init init-new check account platform start) do if "%ACTION%"=="%%A" goto valid
echo Usage: dev.cmd [init^|init-new^|check^|account^|platform^|start] 1>&2
exit /b 2
:valid
set "MODULES=studio-platform-java"
if "%ACTION%"=="platform" set "MODULES=%MODULES%,studio-knowledge-java"
if "%ACTION%"=="start" set "MODULES=%MODULES%,studio-knowledge-java,studio-agent-java"
set "BUILD=%CD%\output\dev-build"
echo Building %MODULES% with Maven Wrapper (first run downloads dependencies)...
call mvnw.cmd -q -ntp -pl "%MODULES%" -am -Dmaven.test.skip=true "-Dstudio.build.directory=%BUILD%" package
if errorlevel 1 exit /b 1
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
"%JAVA%" -Dfile.encoding=UTF-8 -Djdk.console=java.base -Dloader.main=io.agentstudio.platform.dev.StudioDev -cp "%BUILD%\studio-platform-java\studio-platform-java-0.1.0.jar" org.springframework.boot.loader.launch.PropertiesLauncher "%ACTION%"
exit /b %errorlevel%
