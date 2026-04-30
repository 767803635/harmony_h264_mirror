@echo off
setlocal
set "ROOT=%~dp0"
set "JAVAC="

if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javac.exe" set "JAVAC=%JAVA_HOME%\bin\javac.exe"
if not defined JAVAC for %%I in (javac.exe) do set "JAVAC=%%~$PATH:I"

if not defined JAVAC (
  echo [ERROR] javac.exe not found.
  echo [ERROR] Set JAVA_HOME to a full JDK 17+ / 21+ or add javac to PATH.
  exit /b 1
)

set "CP=%ROOT%DevecoTesting-Hypium\lib\*"
"%JAVAC%" -cp "%CP%" "%ROOT%standalone\com\intellij\ui\JBColor.java" "%ROOT%standalone\com\intellij\openapi\diagnostic\Logger.java" "%ROOT%standalone\HypiumStandalone.java"
if errorlevel 1 exit /b 1

echo [OK] Java standalone compiled successfully.
endlocal
