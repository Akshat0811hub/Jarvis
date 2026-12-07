<#
.SYNOPSIS
    Safe, root-free ADB installer for Project J.A.R.V.I.S. on OnePlus 13 (Android 16).
    Uses official Android SDK platform-tools (adb.exe). Zero bootloader/root changes.
#>
param(
    [string]$ApkPath = "$PSScriptRoot\..\dist\android\JARVIS-Android-1.2.0-signed.apk"
)

$ErrorActionPreference = "Stop"
$adb = "C:\Users\D552266\Android\Sdk\platform-tools\adb.exe"

if (-not (Test-Path $adb)) {
    throw "adb.exe not found at $adb"
}
if (-not (Test-Path $ApkPath)) {
    throw "Signed APK not found at $ApkPath"
}

Write-Host "=== Project J.A.R.V.I.S. Safe USB Installer (OnePlus 13) ===" -ForegroundColor Cyan
Write-Host "Checking connected Android devices..."
& $adb devices

Write-Host "`nInstalling $ApkPath ..." -ForegroundColor Yellow
& $adb install -r -d $ApkPath
Write-Host "Installation complete! Launch J.A.R.V.I.S. on your OnePlus 13." -ForegroundColor Green
