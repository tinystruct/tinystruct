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

@REM Resolve a JDK: JAVA_HOME, then local %ROOT%\jdk-17, then java on PATH,
@REM otherwise download Temurin 17 into %ROOT%\jdk-17 (no system changes).
set "JAVA_CMD="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_CMD=%JAVA_HOME%\bin\java.exe"
if defined JAVA_CMD goto :java_ready

if exist "%ROOT%\jdk-17\bin\java.exe" (
    set "JAVA_HOME=%ROOT%\jdk-17"
    set "JAVA_CMD=%ROOT%\jdk-17\bin\java.exe"
    goto :java_ready
)

if not defined JAVA_HOME (
    where java >nul 2>&1
    if not errorlevel 1 (
        set "JAVA_CMD=java"
        goto :java_ready
    )
)

echo JDK not found. Downloading OpenJDK 17 (Temurin) to %ROOT%\jdk-17 ...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; [Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12; $ProgressPreference='SilentlyContinue'; $root=(Resolve-Path '%ROOT%').Path; $tmp=Join-Path $root '.jdk-install'; if(Test-Path $tmp){Remove-Item -Recurse -Force $tmp}; New-Item -ItemType Directory -Path $tmp | Out-Null; $zip=Join-Path $tmp 'jdk.zip'; Invoke-WebRequest -UseBasicParsing -Uri 'https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse' -OutFile $zip; Expand-Archive -Path $zip -DestinationPath $tmp -Force; $dir=Get-ChildItem $tmp -Directory | Select-Object -First 1; if(Test-Path (Join-Path $root 'jdk-17')){Remove-Item -Recurse -Force (Join-Path $root 'jdk-17')}; Move-Item $dir.FullName (Join-Path $root 'jdk-17'); Remove-Item -Recurse -Force $tmp"
if errorlevel 1 (
    echo Error: automatic JDK installation failed. Please install JDK 17+ and set JAVA_HOME. >&2
    exit /B 1
)
if not exist "%ROOT%\jdk-17\bin\java.exe" (
    echo Error: JDK installation did not produce a usable java.exe. >&2
    exit /B 1
)
echo OpenJDK 17 installed to %ROOT%\jdk-17
set "JAVA_HOME=%ROOT%\jdk-17"
set "JAVA_CMD=%ROOT%\jdk-17\bin\java.exe"

:java_ready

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
"%JAVA_CMD%" -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -cp "%classpath%" org.tinystruct.system.Dispatcher %*