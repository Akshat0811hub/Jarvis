# Project J.A.R.V.I.S. — Private Personal AI Ecosystem (Android + Windows)

Project J.A.R.V.I.S. is a private, local-first, end-to-end encrypted personal AI operating ecosystem connecting an **Android phone (OnePlus 13, Android 16, 100% root-free)** and a **Windows 11 laptop** over local LAN Wi-Fi and remote private mesh VPN (**Tailscale / WireGuard**).

## Key Highlights
- **Zero Public Exposure**: Never exposes laptop ports to the public internet. Enforces RFC1918 LAN + Tailscale/WireGuard CGNAT (`100.64.0.0/10`) IP boundary.
- **Mutual Cryptographic Authentication**: Unique NIST P-256 ECDSA + ECDH device identities protected by **Windows DPAPI** and **Android Keystore (`EncryptedSharedPreferences`)**, with HKDF-SHA256 + **AES-256-GCM** encrypted envelopes, rotating 60-minute sessions, and instant device revocation.
- **Typed Command Registry & Permission Categories (A/B/C/D)**: Zero arbitrary shell execution. Category D sensitive actions (restart, shutdown, logout, device revocation) strictly require explicit confirmation tokens.
- **Emergency Lockdown (`"Jarvis, lockdown"`)**: Immediately revokes active sessions, pauses remote commands, preserves local functionality, and requires owner re-authentication.
- **Two-Way Live Location & Find My Devices**: Uses official Android `LocationManager` and Windows `Windows.Devices.Geolocation.Geolocator`. Never fabricates GPS coordinates; honestly reports `Available`, `Approximate`, `PermissionDenied`, `Unavailable`, `Paused`, or `OfflineCached`.
- **Hardware-Adaptive Local-First AI**: Dynamically inspects actual laptop CPU, RAM, GPU, and storage to select optimal local Ollama models (e.g., `llama3.2:3b` on 16 GB integrated-GPU laptops). Supports English, Hindi, and Hinglish.
- **Encrypted File Sharing**: Chunked AES-256-GCM transport with SHA-256 integrity verification and strict folder allowlists (path traversal blocked).

## Monorepo Structure
```
JARVIS/
├── android/         # Kotlin + Jetpack Compose Android app (18 screens, root-free)
├── windows/         # C# / .NET 8 WPF Companion (11 screens) + Jarvis.Core + Jarvis.Tests
├── shared/          # Canonical encrypted protocol & command registry (protocol.json)
├── local-ai/        # Hardware-adaptive Ollama & STT model profiles
├── networking/      # WireGuard / Tailscale setup guide & Windows Firewall hardening script
├── security/        # Security architecture & threat model
├── documentation/   # Installation, Testing Report, Troubleshooting guides
├── scripts/         # Standard-user Windows installer, Inno Setup script, Security Audit
└── .github/         # GitHub Actions CI (Windows, Android, Security checks)
```

## Voice Desk

[Jarvis Voice Desk](voice-agent/README.md) adds a standalone dashboard for calls, WhatsApp messages and email, with a local demo and separate live provider setup.
