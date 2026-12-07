<#
.SYNOPSIS
    Standard-user Windows Installer for Project J.A.R.V.I.S. Companion.
    Installs into %LOCALAPPDATA%\Programs\ProjectJARVIS, creates Start Menu & Desktop shortcuts,
    and requires ZERO administrator privileges.
#>
param(
    [string]$SourceDir = "$PSScriptRoot\..\dist\windows\app",
    [string]$InstallDir = "$env:LOCALAPPDATA\Programs\ProjectJARVIS"
)

$ErrorActionPreference = "Stop"

Write-Host "=== Installing Project J.A.R.V.I.S. Companion (Standard User) ===" -ForegroundColor Cyan

if (-not (Test-Path "$SourceDir\Jarvis.Companion.exe")) {
    throw "Jarvis.Companion.exe not found in $SourceDir. Run dotnet publish first."
}

New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
Copy-Item -Path "$SourceDir\*" -Destination $InstallDir -Recurse -Force

$exePath = Join-Path $InstallDir "Jarvis.Companion.exe"
$wsh = New-Object -ComObject WScript.Shell

# Desktop shortcut
$desktopShortcut = $wsh.CreateShortcut((Join-Path ([Environment]::GetFolderPath("Desktop")) "J.A.R.V.I.S. Companion.lnk"))
$desktopShortcut.TargetPath = $exePath
$desktopShortcut.WorkingDirectory = $InstallDir
$desktopShortcut.Description = "Project J.A.R.V.I.S. Private Personal AI Companion"
$desktopShortcut.Save()

# Start Menu shortcut
$startMenuDir = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\Project JARVIS"
New-Item -ItemType Directory -Force -Path $startMenuDir | Out-Null
$startShortcut = $wsh.CreateShortcut((Join-Path $startMenuDir "J.A.R.V.I.S. Companion.lnk"))
$startShortcut.TargetPath = $exePath
$startShortcut.WorkingDirectory = $InstallDir
$startShortcut.Save()

Write-Host "Installed successfully to: $InstallDir" -ForegroundColor Green
Write-Host "Shortcuts created on Desktop and Start Menu." -ForegroundColor Green
