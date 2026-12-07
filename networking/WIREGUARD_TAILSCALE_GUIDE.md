# Project J.A.R.V.I.S. — Private Mesh Networking Guide (WireGuard / Tailscale)

## Security Principle
JARVIS **never** exposes your Windows laptop's control port (`8443`) to the public internet, never uses port forwarding on your home router, and never routes personal commands through an unauthenticated public relay.

## How Cross-Network Connectivity Works
1. **Same Wi-Fi (Local LAN)**:
   - JARVIS Companion advertises its presence via an authenticated local LAN beacon (UDP `8444`) and listens on TLS/WSS port `8443`.
   - Connection state: `ConnectedLocally`.
2. **Different Networks (Mobile Data ↔ Home Wi-Fi / Travelling)**:
   - Install **Tailscale** (WireGuard-based zero-config private mesh) or **WireGuard** on both your OnePlus 13 and your Windows laptop using your own private account/keys.
   - JARVIS automatically detects the private `100.x.y.z` (Tailscale CGNAT) or WireGuard tunnel interface on Windows and includes it in the QR Pairing Payload alongside the LAN IP.
   - When your OnePlus 13 leaves home Wi-Fi, the Android client automatically fails over from the LAN endpoint to the encrypted Tailscale/WireGuard endpoint with exponential backoff.
   - Connection state: `ConnectedRemotely`.

## Quick Setup (Tailscale — Recommended, Root-Free)
1. Install Tailscale on Windows: `winget install Tailscale.Tailscale`
2. Install Tailscale on OnePlus 13 from Google Play Store.
3. Sign in to the same personal Tailscale tailnet on both devices.
4. Run `networking/harden-firewall.ps1` (optional, recommended) to enforce that port `8443` accepts traffic ONLY from LAN + `100.64.0.0/10`.
5. Open JARVIS Companion on Windows → **Device Pairing** → Scan the QR code with JARVIS on OnePlus 13.
6. Both devices now carry both the LAN IP and the WireGuard/Tailscale IP and switch seamlessly.
