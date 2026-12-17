<#
  Builds Cocoon for Windows from your own copy of the Cocoon Android app (.apk).

  The APK is not part of this project: you supply it, and everything is made from it on this
  PC. Nothing is uploaded. Needs: Java 21 (JDK) on this PC, and internet access
  the first time (Gradle downloads its build tools and libraries from Maven).

  Usage:  .\Build-Cocoon.ps1                     (asks for the APK)
          .\Build-Cocoon.ps1 -Apk C:\path\cocoon.apk
  Then start Cocoon with Cocoon.bat in this folder.
#>
param([string]$Apk)
# 'Continue': Windows PowerShell 5.1 turns a program's ordinary stderr output (java -version,
# Gradle warnings) into an error under 'Stop'. Failures are checked by exit code instead.
$ErrorActionPreference = 'Continue'
Set-Location -LiteralPath $PSScriptRoot

function Fail($msg) { Write-Host ""; Write-Host "  $msg" -ForegroundColor Red; Write-Host ""; exit 1 }

# --- Prerequisites --------------------------------------------------------------------------
$javaOk = $false
foreach ($j in @("$env:JAVA_HOME\bin\java.exe", (Get-Command java -ErrorAction SilentlyContinue).Source)) {
    if ($j -and (Test-Path -LiteralPath $j)) {
        $v = (& $j -version 2>&1 | Out-String)
        if ($v -match 'version "(\d+)') { if ([int]$Matches[1] -ge 21) { $javaOk = $true; break } }
    }
}
if (-not $javaOk) { Fail "Java 21 (a JDK) is needed. Install one, e.g. https://adoptium.net (Temurin 21), then run this again." }

# --- The APK ------------------------------------------------------------------------------
if (-not $Apk) {
    Add-Type -AssemblyName System.Windows.Forms
    $dlg = New-Object System.Windows.Forms.OpenFileDialog
    $dlg.Title = 'Choose your Cocoon .apk'
    $dlg.Filter = 'Android app (*.apk)|*.apk|All files (*.*)|*.*'
    if ($dlg.ShowDialog() -ne 'OK') { Fail "No APK chosen." }
    $Apk = $dlg.FileName
}
if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) { Fail "APK not found: $Apk" }
$Apk = (Resolve-Path -LiteralPath $Apk).Path
$zip = [IO.File]::OpenRead($Apk); $sig = New-Object byte[] 2; [void]$zip.Read($sig, 0, 2); $zip.Close()
if ($sig[0] -ne 0x50 -or $sig[1] -ne 0x4B) { Fail "That file is not an APK (not a zip archive): $Apk" }

# --- Build --------------------------------------------------------------------------------
Write-Host "Building Cocoon for Windows from $Apk"
Write-Host "(the first build downloads tools and takes several minutes)"
& .\gradlew.bat --console=plain translate :host:launcher "-Pcocoon.apk=$Apk"
if ($LASTEXITCODE -ne 0) { Fail "The build failed (see the messages above)." }

Write-Host ""
Write-Host "  Done. Start Cocoon with Cocoon.bat in this folder." -ForegroundColor Green
Write-Host "  Its settings and files are kept in the 'data' folder here."
Write-Host ""
