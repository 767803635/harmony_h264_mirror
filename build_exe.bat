@echo off
setlocal
set "ROOT=%~dp0"
set "JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.11.10-hotspot\"
set "JPACKAGE=%JAVA_HOME%\bin\jpackage.exe"
set "JAR=%JAVA_HOME%\bin\jar.exe"
set "BUILD=%ROOT%build\jpackage-input"
set "DIST=%ROOT%dist"

if not exist "%JPACKAGE%" (
  echo [ERROR] jpackage.exe not found: "%JPACKAGE%"
  echo [ERROR] Android Studio JBR is not a full JDK distribution with jpackage.
  echo [ERROR] Install or point JAVA_HOME to a full JDK 17+ / 21+ that contains bin\jpackage.exe.
  exit /b 1
)

call "%ROOT%compile_standalone.bat" || exit /b 1

if exist "%BUILD%" rmdir /s /q "%BUILD%"
mkdir "%BUILD%" || exit /b 1

pushd "%ROOT%standalone" || exit /b 1
"%JAR%" --create --file "%BUILD%\hypium-standalone.jar" *.class com || exit /b 1
popd

if not exist "%BUILD%\lib" mkdir "%BUILD%\lib"
xcopy "%ROOT%DevecoTesting-Hypium\lib" "%BUILD%\lib" /E /I /Y >nul || exit /b 1

"%JPACKAGE%" ^
  --type app-image ^
  --name HypiumMirror ^
  --dest "%DIST%" ^
  --input "%BUILD%" ^
  --main-jar hypium-standalone.jar ^
  --main-class HypiumStandalone ^
  --java-options "-Dfile.encoding=UTF-8" ^
  --java-options "-Dsun.stdout.encoding=UTF-8" ^
  --java-options "-Dsun.stderr.encoding=UTF-8" ^
  --app-version 1.0.0 ^
  --vendor "Hypium Mirror" || exit /b 1

echo.
echo Built: "%DIST%\HypiumMirror\HypiumMirror.exe"
endlocal
