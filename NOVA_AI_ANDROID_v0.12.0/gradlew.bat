@echo off
setlocal
set GRADLE_VERSION=9.4.1
set BASE=%USERPROFILE%\.gradle\wrapper\dists\gradle-%GRADLE_VERSION%-bin\nova-bootstrap
set GRADLE_HOME_DIR=%BASE%\gradle-%GRADLE_VERSION%
if not exist "%GRADLE_HOME_DIR%\bin\gradle.bat" (
  if not exist "%BASE%" mkdir "%BASE%"
  powershell -NoProfile -ExecutionPolicy Bypass -Command "Invoke-WebRequest -Uri 'https://services.gradle.org/distributions/gradle-%GRADLE_VERSION%-bin.zip' -OutFile '%BASE%\gradle.zip'; Expand-Archive -Force '%BASE%\gradle.zip' '%BASE%'"
)
call "%GRADLE_HOME_DIR%\bin\gradle.bat" -p "%~dp0" %*
endlocal
