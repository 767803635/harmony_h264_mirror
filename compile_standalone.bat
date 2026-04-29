@echo off
setlocal
set "JAVA_HOME=E:\Program Files\Android\Android Studio\jbr"
set "JAVAC=%JAVA_HOME%\bin\javac.exe"
set "CP=DevecoTesting-Hypium\lib\*"
"%JAVAC%" -cp "%CP%" "standalone\com\intellij\ui\JBColor.java" "standalone\com\intellij\openapi\diagnostic\Logger.java" "standalone\HypiumStandalone.java"
endlocal
