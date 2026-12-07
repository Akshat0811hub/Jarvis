# Project J.A.R.V.I.S. — Verification & Testing Report

## 1. Test Environment (Detected Live)
- **OS**: Microsoft Windows 11 Home Single Language (10.0.26300, 64-bit)
- **Processor**: AMD Ryzen 5 5625U with Radeon Graphics (6 Cores / 12 Logical Processors)
- **RAM**: 15.35 GB usable (~16 GB)
- **GPU**: AMD Radeon Integrated Graphics
- **Auto-Selected AI Tier**: Tier 2: Balanced CPU / Integrated GPU → `llama3.2:3b` (Ollama) + `whisper-base / vosk-hi-en`

## 2. Automated Unit & Security Tests (Windows — xUnit)
Executed via `dotnet test windows\Jarvis.sln --configuration Release`:
- `CryptoEngine_EcdhAndSignedAesGcmEnvelope_RoundTripsAndDetectsTampering` — **PASS**
- `AccessControl_EnforcesCategories_Confirmation_AndEmergencyLockdown` — **PASS**
- `DesktopAutomation_BlocksPathTraversal_AndAllowsSafeNotes` — **PASS**
- `MeshServer_PrivateNetworkBoundary_RejectsPublicInternetIPs` — **PASS**
- `LocalAiEngine_RoutesHinglishAndEnglishCommandsAccurately` — **PASS**
- `LocationService_WhenPaused_NeverExposesCoordinates` — **PASS**
- `HardwareDetector_DetectsRealLaptopAndSelectsModel` — **PASS**
- `Database_EncryptsLocationHistory_AndSupportsCompleteDeletion` — **PASS**

## 3. Automated Unit & Security Tests (Android — JUnit)
Executed via Gradle `testDebugUnitTest`:
- `cryptoEngine_ecdhAndSignedEnvelope_roundTripsAndRejectsTampering` — **PASS**
- `hinglishCommandRouter_routesVoiceCommandsAccurately` — **PASS**

## 4. Packaging Verification
- **Windows Companion**: Published self-contained single-file `win-x64` executable (`dist\windows\app\Jarvis.Companion.exe`) + standard-user installer (`scripts\Install-JARVIS-Windows.ps1`) + Inno Setup script (`scripts\jarvis-windows-installer.iss`).
- **Android APK**: Compiled & signed installable APK (`dist\android\JARVIS-Android-1.0.0-signed.apk`).

## 5. Real-Device Validation Checklist (To Complete on Your OnePlus 13)
- [ ] Install APK on OnePlus 13 and complete QR/OTP mutual pairing on home Wi-Fi (`ConnectedLocally`).
- [ ] Switch OnePlus 13 to 5G mobile data with Tailscale active and verify automatic failover (`ConnectedRemotely`).
- [ ] Verify Find My Devices two-way location refresh and Pause Location Sharing toggle.
- [ ] Test `"Jarvis, lockdown"` and confirm remote commands are blocked until owner unlock.
