@echo off
rem Double-click (or drop your Cocoon .apk on this file): opens the Cocoon for Windows builder window.
rem Command line without the window: powershell -File Build-Cocoon.ps1 -Apk C:\path\cocoon.apk
if "%~1"=="" (
  start "" powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0Cocoon-Builder.ps1"
) else (
  start "" powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0Cocoon-Builder.ps1" -Apk "%~1"
)
