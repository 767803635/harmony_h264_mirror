@echo off
setlocal
set "ROOT=%~dp0"
set "JPACKAGE="
set "JAR="
set "BUILD=%ROOT%build\jpackage-input"
set "DIST=%ROOT%dist"

if defined JAVA_HOME if exist "%JAVA_HOME%\bin\jpackage.exe" set "JPACKAGE=%JAVA_HOME%\bin\jpackage.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\jar.exe" set "JAR=%JAVA_HOME%\bin\jar.exe"
if not defined JPACKAGE for %%I in (jpackage.exe) do set "JPACKAGE=%%~$PATH:I"
if not defined JAR for %%I in (jar.exe) do set "JAR=%%~$PATH:I"

if not defined JPACKAGE (
  echo [ERROR] jpackage.exe not found.
  echo [ERROR] Use a full JDK 17+ / 21+ and set JAVA_HOME or add jpackage to PATH.
  exit /b 1
)
if not defined JAR (
  echo [ERROR] jar.exe not found.
  echo [ERROR] Use a full JDK 17+ / 21+ and set JAVA_HOME or add jar to PATH.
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
