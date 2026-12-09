@rem ***************************************************************************
@rem Copyright  (c) 2025 James M. Zhou
@rem
@rem Licensed under the Apache License, Version 2.0 (the "License");
@rem you may not use this file except in compliance with the License.
@rem You may obtain a copy of the License at
@rem
@rem    http://www.apache.org/licenses/LICENSE-2.0
@rem
@rem Unless required by applicable law or agreed to in writing, software
@rem distributed under the License is distributed on an "AS IS" BASIS,
@rem WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
@rem See the License for the specific language governing permissions and
@rem limitations under the License.
@rem ***************************************************************************
@echo off

@REM Set the local Maven repository path for tinystruct.jar
set "MAVEN_REPO=%USERPROFILE%\.m2\repository\org\tinystruct\tinystruct"
@REM Consolidate classpath entries, initialize ROOT and VERSION
set "ROOT=%~dp0.."
set "VERSION={%VERSION%}"

@REM Strip launcher-only flags while preserving remaining arguments verbatim
set "UPGRADE_JDK=0"
set "SKIP_JDK_CHECK=0"
if "%TINYSTRUCT_SKIP_JDK_CHECK%"=="1" set "SKIP_JDK_CHECK=1"
if /i "%TINYSTRUCT_SKIP_JDK_CHECK%"=="true" set "SKIP_JDK_CHECK=1"
set "APP_ARGS=%*"
for %%A in (%*) do (
    if /i "%%~A"=="--upgrade-jdk" set "UPGRADE_JDK=1"
    if /i "%%~A"=="--skip-jdk-check" set "SKIP_JDK_CHECK=1"
)
if "%UPGRADE_JDK%"=="1" call set "APP_ARGS=%%APP_ARGS:--upgrade-jdk=%%"
if "%SKIP_JDK_CHECK%"=="1" call set "APP_ARGS=%%APP_ARGS:--skip-jdk-check=%%"

@REM Define the paths for tinystruct jars in the project lib folder and Maven repository
set "PROJECT_LIB_JAR=%ROOT%\lib\tinystruct-%VERSION%.jar"
set "DEFAULT_JAR_FILE=%MAVEN_REPO%\%VERSION%\tinystruct-%VERSION%.jar"
set "DEFAULT_JAR_FILE_WITH_DEPENDENCIES=%MAVEN_REPO%\%VERSION%\tinystruct-%VERSION%-jar-with-dependencies.jar"

REM Check which jar to use for extracting Maven Wrapper
if exist "%PROJECT_LIB_JAR%" (
    set "JAR_PATH=%PROJECT_LIB_JAR%"
) else if exist "%DEFAULT_JAR_FILE_WITH_DEPENDENCIES%" (
    set "JAR_PATH=%DEFAULT_JAR_FILE_WITH_DEPENDENCIES%"
) else (
    set "JAR_PATH=%DEFAULT_JAR_FILE%"
)

@REM Resolve a JDK: JAVA_HOME, then java on PATH, then local %ROOT%\jdk-21 or %ROOT%\jdk-17,
@REM otherwise download Temurin 21 LTS into %ROOT%\jdk-21 (no system changes).
@REM A JDK older than 21 is replaced by %ROOT%\jdk-21 when that folder exists.
@REM Keep %ROOT% out of parenthesized blocks: a ")" in the project path would break parsing.
set "JDK_DECLINED_MARKER=%ROOT%\.jdk-upgrade-declined"
set "JAVA_CMD="
if not "%UPGRADE_JDK%"=="1" goto :resolve_jdk
if exist "%ROOT%\jdk-21\bin\java.exe" goto :upgrade_ready
call :install_jdk21
if errorlevel 1 (
    echo Error: automatic JDK 21 upgrade failed. Please install JDK 21+ manually and set JAVA_HOME. >&2
    exit /B 1
)
:upgrade_ready
set "JAVA_HOME=%ROOT%\jdk-21"
set "JAVA_CMD=%ROOT%\jdk-21\bin\java.exe"
set "HAS_APP_ARGS="
for %%A in (%APP_ARGS%) do set "HAS_APP_ARGS=1"
if defined HAS_APP_ARGS goto :java_ready
echo OpenJDK 21 is ready at %ROOT%\jdk-21
exit /B 0

:resolve_jdk
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_CMD=%JAVA_HOME%\bin\java.exe"
if defined JAVA_CMD goto :java_ready

if not defined JAVA_HOME (
    where java >nul 2>&1
    if not errorlevel 1 (
        set "JAVA_CMD=java"
        goto :java_ready
    )
)

if exist "%ROOT%\jdk-21\bin\java.exe" (
    set "JAVA_HOME=%ROOT%\jdk-21"
    set "JAVA_CMD=%ROOT%\jdk-21\bin\java.exe"
    goto :java_ready
)

if exist "%ROOT%\jdk-17\bin\java.exe" (
    set "JAVA_HOME=%ROOT%\jdk-17"
    set "JAVA_CMD=%ROOT%\jdk-17\bin\java.exe"
    goto :java_ready
)

echo JDK not found.
call :install_jdk21
if errorlevel 1 (
    echo Error: automatic JDK installation failed. Please install JDK 21+ ^(or 17+^) and set JAVA_HOME. >&2
    exit /B 1
)

:java_ready
if "%UPGRADE_JDK%"=="1" goto :after_jdk_check
set "LOCAL_JDK21="
if exist "%ROOT%\jdk-21\bin\java.exe" set "LOCAL_JDK21=1"
if not defined LOCAL_JDK21 if "%SKIP_JDK_CHECK%"=="1" goto :after_jdk_check
set "JAVA_MAJOR=0"
@REM %%JAVA_CMD%% is expanded by the child cmd, so a ")" in the path cannot end the FOR clause early
for /f tokens^=2^ delims^=^" %%V in ('""%%JAVA_CMD%%" -version 2>&1 | findstr /i "version""') do (
    for /f "tokens=1,2 delims=._-" %%A in ("%%V") do (
        if "%%A"=="1" (
            set "JAVA_MAJOR=%%B"
        ) else (
            set "JAVA_MAJOR=%%A"
        )
    )
)
set "_JAVA_MAJ_NUM=0"
set /a "_JAVA_MAJ_NUM=JAVA_MAJOR" 2>nul
if %_JAVA_MAJ_NUM% GEQ 21 goto :after_jdk_check
@REM Older or unknown JDK: switch to the local JDK 21 if one has been installed
if defined LOCAL_JDK21 goto :use_local_jdk21
if "%SKIP_JDK_CHECK%"=="1" goto :after_jdk_check
if %_JAVA_MAJ_NUM% LEQ 0 goto :after_jdk_check
if exist "%JDK_DECLINED_MARKER%" goto :jdk_notice

powershell -NoProfile -Command "if ([Environment]::UserInteractive -and -not [Console]::IsInputRedirected) { exit 0 } else { exit 1 }" >nul 2>&1
if errorlevel 1 goto :jdk_notice
echo Notice: Detected JDK %_JAVA_MAJ_NUM%. Virtual threads ^(server.virtual_threads=true^) require JDK 21+.
set "JDK_UPGRADE_REPLY="
set /p "JDK_UPGRADE_REPLY=Upgrade to local OpenJDK 21 in %ROOT%\jdk-21 now? [y/N]: "
call :handle_jdk_upgrade_prompt
goto :after_jdk_check

:use_local_jdk21
set "JAVA_HOME=%ROOT%\jdk-21"
set "JAVA_CMD=%ROOT%\jdk-21\bin\java.exe"
goto :after_jdk_check

:jdk_notice
echo Notice: Running on JDK %_JAVA_MAJ_NUM%. Virtual threads require JDK 21+; run 'bin\dispatcher.cmd --upgrade-jdk' to upgrade. >&2
:after_jdk_check

@REM Check if the Maven Wrapper is already available
if not exist "%ROOT%\mvnw.cmd" (
    echo Maven Wrapper not found. Extracting from JAR...

    @REM Run Java code to extract the ZIP file from the JAR
    "%JAVA_CMD%" -cp "%JAR_PATH%" org.tinystruct.system.Dispatcher maven-wrapper --jar-file-path "%JAR_PATH%" --destination-dir "%ROOT%"

    if exist "%ROOT%\maven-wrapper.zip" (
        @REM Now unzip the Maven Wrapper files
        powershell -Command "Expand-Archive -Path '%ROOT%\maven-wrapper.zip' -DestinationPath '%ROOT%'"
        @REM Delete the ZIP file after extraction
        del /F /Q "%ROOT%\maven-wrapper.zip"
        echo Maven wrapper setup completed.
    ) else (
        echo Error: Maven wrapper ZIP file not found in JAR.
        exit /B 1
    )
)

set "classpath=%ROOT%\target\classes;%ROOT%\lib\tinystruct-%VERSION%-jar-with-dependencies.jar;%ROOT%\lib\tinystruct-%VERSION%.jar;%ROOT%\lib\*;%ROOT%\WEB-INF\lib\*;%ROOT%\WEB-INF\classes;%USERPROFILE%\.m2\repository\org\tinystruct\tinystruct\%VERSION%\tinystruct-%VERSION%-jar-with-dependencies.jar;%USERPROFILE%\.m2\repository\org\tinystruct\tinystruct\%VERSION%\tinystruct-%VERSION%.jar"

@REM Use UTF-8 for the console and the JVM so non-ASCII text (e.g. Chinese) is not garbled
chcp 65001 >nul

@REM Run Java application
"%JAVA_CMD%" -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -cp "%classpath%" org.tinystruct.system.Dispatcher %APP_ARGS%
exit /B %ERRORLEVEL%

:handle_jdk_upgrade_prompt
if /i "%JDK_UPGRADE_REPLY%"=="y" goto :do_jdk_upgrade
if /i "%JDK_UPGRADE_REPLY%"=="yes" goto :do_jdk_upgrade
@REM Remember the answer so the question is not repeated on every run
type nul > "%JDK_DECLINED_MARKER%" 2>nul
echo Continuing with JDK %_JAVA_MAJ_NUM%. You will not be asked again; upgrade later with: bin\dispatcher.cmd --upgrade-jdk
exit /B 0

:do_jdk_upgrade
call :install_jdk21
if errorlevel 1 (
    echo Warning: JDK 21 upgrade failed. Continuing with JDK %_JAVA_MAJ_NUM%; you can retry later with: bin\dispatcher.cmd --upgrade-jdk >&2
)
exit /B 0

:install_jdk21
set "JDK_ARCH=x64"
if /i "%PROCESSOR_ARCHITECTURE%"=="ARM64" set "JDK_ARCH=aarch64"
echo Downloading OpenJDK 21 (Temurin) to %ROOT%\jdk-21 ...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; [Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12; $ProgressPreference='SilentlyContinue'; $root=(Resolve-Path '%ROOT%').Path; $tmp=Join-Path $root '.jdk-install'; if(Test-Path $tmp){Remove-Item -Recurse -Force $tmp}; New-Item -ItemType Directory -Path $tmp | Out-Null; $zip=Join-Path $tmp 'jdk.zip'; Invoke-WebRequest -UseBasicParsing -Uri 'https://api.adoptium.net/v3/binary/latest/21/ga/windows/%JDK_ARCH%/jdk/hotspot/normal/eclipse' -OutFile $zip; Expand-Archive -Path $zip -DestinationPath $tmp -Force; $dir=Get-ChildItem $tmp -Directory | Select-Object -First 1; if(Test-Path (Join-Path $root 'jdk-21')){Remove-Item -Recurse -Force (Join-Path $root 'jdk-21')}; Move-Item $dir.FullName (Join-Path $root 'jdk-21'); Remove-Item -Recurse -Force $tmp"
if errorlevel 1 exit /B 1
if not exist "%ROOT%\jdk-21\bin\java.exe" exit /B 1
echo OpenJDK 21 installed to %ROOT%\jdk-21
set "JAVA_HOME=%ROOT%\jdk-21"
set "JAVA_CMD=%ROOT%\jdk-21\bin\java.exe"
exit /B 0
