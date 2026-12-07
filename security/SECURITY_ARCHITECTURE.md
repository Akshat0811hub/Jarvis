# Project J.A.R.V.I.S. — Security Architecture & Threat Model

## 1. Core Security Guarantees & Honest Boundaries
- **Mutual Device Authentication**: Every device generates a unique asymmetric cryptographic identity (Ed25519 / ECDSA P-256) stored in platform hardware/OS key protection (`Windows DPAPI` on Windows, `Android Keystore` on Android).
- **End-to-End Application Encryption**: All command payloads, location updates, and file chunks are encrypted with **AES-256-GCM** using session keys derived via **ECDH + HKDF-SHA256**, on top of private mesh VPN encryption (WireGuard/Tailscale).
- **Zero Arbitrary Shell Execution**: The AI model and remote protocol can ONLY invoke typed commands registered in `shared/protocol.json`. Arbitrary `cmd.exe` / `powershell.exe` / `sh` execution is structurally impossible.
- **Granular Permission Categories (A / B / C / D)**:
  - **Category A (Basic)**: Status, battery, local AI chat.
  - **Category B (Device Operations)**: Allowlisted apps, lock, ring, media, volume, browser.
  - **Category C (Personal Info)**: Allowlisted files, location, screenshots (explicit grant), notification summaries.
  - **Category D (Sensitive)**: Restart, shutdown, logout, device revocation — **always** require explicit confirmation.
- **Emergency Lockdown (`"Jarvis, lockdown"`)**: Immediately cancels pending tasks, revokes all active remote sessions, pauses remote command intake, preserves local-only functionality, and requires owner re-authentication to restore remote access.
- **Honest Security Posture**: Local-first AI and encrypted transport substantially reduce cloud exposure, but no software system is immune to endpoint compromise (e.g., malware already running inside the user's Windows/Android session). Physical device security, OS updates, and strong screen locks remain essential.

## 2. Explicit Prohibitions Enforced in Code
- No hardcoded secrets, API keys, or default passwords.
- No public unauthenticated WebSockets or exposed WAN ports.
- No silent microphone recording, silent camera capture, or silent location tracking.
- No password or OTP harvesting.
- No root, custom ROM, or bootloader modification on Android.
- No automatic remote device wipe.
