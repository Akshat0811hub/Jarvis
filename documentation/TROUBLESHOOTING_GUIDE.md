# Project J.A.R.V.I.S. — Troubleshooting Guide

## 1. Phone Cannot Connect to Laptop on Mobile Data
- Confirm **Tailscale** (or WireGuard) is active on both Windows and OnePlus 13.
- Verify the laptop is awake and powered on — when the laptop is asleep or shut down, JARVIS intentionally reports `DeviceUnavailable` / `Offline`.
- Verify Windows Firewall allows TCP `8443` from `100.64.0.0/10` (run `networking/harden-firewall.ps1`).

## 2. Windows Laptop Location Shows `PermissionDenied` or `Unavailable`
- Open **Windows Settings → Privacy & security → Location** and enable **Location services** and **Let desktop apps access your location**.
- Laptops without a hardware GPS receiver rely on Wi-Fi positioning; JARVIS will mark such fixes as `Approximate` and never fabricates coordinates.

## 3. OnePlus 13 Lock Phone Command Says Admin Not Enabled
- Open **Android Settings → Security & privacy → Device admin apps** and enable **J.A.R.V.I.S.** (grants `force-lock` only; remote wipe is intentionally excluded).

## 4. Local AI Chat Says Ollama Is Not Running
- Install Ollama (`winget install Ollama.Ollama`) and start it.
- Pull your hardware-recommended model: `ollama pull llama3.2:3b`.
- All typed device-control, location, file, and security commands continue working even without Ollama running.

## 5. Emergency Lockdown Is Active
- Open **JARVIS Companion → 9. Security Centre → Restore from Lockdown (Owner Auth)**.
- Reconnect your paired phone to establish a fresh authenticated session.
