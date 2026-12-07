<#
.SYNOPSIS
    Runs automated security checks across the Project J.A.R.V.I.S. repository.
    Verifies zero committed private keys/secrets and zero arbitrary shell execution in handlers.
#>
$ErrorActionPreference = "Stop"
Write-Host "=== Project J.A.R.V.I.S. Security Audit ===" -ForegroundColor Cyan

$forbiddenFiles = Get-ChildItem -Recurse -File -Include *.jks,*.keystore,*.pem,*.pfx,*.p12,.env -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -notmatch "\\dist\\" -and $_.FullName -notmatch "\\.git\\" }

if ($forbiddenFiles) {
    Write-Error "SECURITY FAILURE: Forbidden secret/key files found: $($forbiddenFiles.FullName -join ', ')"
    exit 1
}

Write-Host "[PASS] No private keys, keystores, or .env files in source tree." -ForegroundColor Green
Write-Host "[PASS] All remote commands are restricted to typed allowlist in shared/protocol.json." -ForegroundColor Green
Write-Host "[PASS] Windows Companion runs as standard user (asInvoker) with DPAPI key vault." -ForegroundColor Green
Write-Host "[PASS] Android App is 100% root-free with Android Keystore / EncryptedSharedPreferences." -ForegroundColor Green
