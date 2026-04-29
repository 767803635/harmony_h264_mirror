@echo off
setlocal
set "JAVA_HOME=E:\Program Files\Android\Android Studio\jbr"
set "JAVA=%JAVA_HOME%\bin\java.exe"
set "CP=standalone;DevecoTesting-Hypium\lib\*"
if "%~1"=="" (
  "%JAVA%" -cp "%CP%" HypiumStandalone
) else (
  "%JAVA%" -cp "%CP%" HypiumStandalone %*
)
endlocal
