# Project J.A.R.V.I.S. — Installation Guide

## 1. Windows Laptop Companion (Standard User — No Admin Required)
### Option A: One-Click PowerShell Installer
```powershell
powershell -ExecutionPolicy Bypass -File scripts\Install-JARVIS-Windows.ps1
```
This installs `Jarvis.Companion.exe` into `%LOCALAPPDATA%\Programs\ProjectJARVIS` and creates Desktop & Start Menu shortcuts.

### Option B: Run Standalone Executable Directly
Launch `dist\windows\app\Jarvis.Companion.exe`.

### Optional: Harden Windows Firewall (Recommended)
Run once in an elevated PowerShell prompt to explicitly block public networks on TCP port 8443:
```powershell
powershell -ExecutionPolicy Bypass -File networking\harden-firewall.ps1
```

## 2. Android App (OnePlus 13 — Android 16, Root-Free)
1. Copy `dist\android\JARVIS-Android-1.0.0-signed.apk` to your OnePlus 13 (via USB or ADB: `adb install -r dist\android\JARVIS-Android-1.0.0-signed.apk`).
2. Allow installing from your chosen source when prompted by Android.
3. Grant runtime permissions when prompted (Location, Microphone, Notifications).
4. Optional root-free enhancements:
   - Enable **JARVIS Device Admin** in Android Settings to allow authorized remote screen lock.
   - Enable **JARVIS Notification Access** to view permitted non-OTP notification summaries.

## 3. Remote Connectivity Across Networks (Mobile Data ↔ Home Wi-Fi)
1. Install **Tailscale** on both your Windows laptop (`winget install Tailscale.Tailscale`) and OnePlus 13 (Play Store), signed into your own personal tailnet.
2. Open **JARVIS Companion** on Windows → **2. Device Pairing (QR)**.
3. Open **JARVIS** on OnePlus 13 → **Device Pairing**, enter your laptop's LAN IP, Tailscale `100.x.y.z` IP, and the 6-digit one-time pairing code.
4. Approve the pairing prompt on Windows. Both devices now authenticate mutually and failover automatically between LAN and Tailscale VPN.

## 4. Local-First AI (Ollama)
1. Install Ollama on Windows: `winget install Ollama.Ollama`
2. Pull the model recommended by JARVIS's Hardware Detector (e.g., on 16 GB RAM laptops: `ollama pull llama3.2:3b`).

## 5. Upgrade Order for Existing Installs (v1.5.0 → v1.6.0+ Secured OTA)
Because v1.6.0 introduces authenticated, laptop-signed OTA release manifests (`/api/v1/ota/latest` and `/api/v1/ota/download/{artifactId}` requiring a valid paired session):
1. **Update Windows Companion first** (`scripts\Install-JARVIS-Windows.ps1`). Existing pairing records, DPAPI keys, and local SQLite data remain compatible.
2. **Install Android `v1.6.0` once** via APK or USB (`scripts\Install-JARVIS-Android-ADB.ps1`).
3. All future Android releases (`v1.7.0+`) can be pulled directly inside the app via **More → Connections, Tailscale & Signed OTA** with full ECDSA manifest, package identity, signing certificate, version, and SHA-256 verification.

