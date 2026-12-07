<#
.SYNOPSIS
    Hardens Windows Firewall rules for Project J.A.R.V.I.S. Companion.
    Allows inbound connections ONLY from RFC1918 private LAN and CGNAT/Tailscale (100.64.0.0/10)
    or WireGuard private subnets. Explicitly blocks public internet exposure.
#>
param(
    [int]$Port = 8443
)

$ErrorActionPreference = "Stop"

$ruleAllow = "JARVIS Companion - Private LAN & VPN Only (TCP $Port)"
$ruleBlock = "JARVIS Companion - Block Public Internet (TCP $Port)"

Write-Host "Configuring Windows Firewall for JARVIS Companion on TCP port $Port..."

# Remove existing rules if re-running
Get-NetFirewallRule -DisplayName $ruleAllow -ErrorAction SilentlyContinue | Remove-NetFirewallRule
Get-NetFirewallRule -DisplayName $ruleBlock -ErrorAction SilentlyContinue | Remove-NetFirewallRule

# Allow ONLY Private LAN (RFC1918) + Tailscale/WireGuard CGNAT (100.64.0.0/10)
New-NetFirewallRule `
    -DisplayName $ruleAllow `
    -Direction Inbound `
    -Action Allow `
    -Protocol TCP `
    -LocalPort $Port `
    -Profile Private,Domain `
    -RemoteAddress @("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "fd7a:115c:a1e0::/48") `
    -Description "Allows JARVIS Companion encrypted WebSocket/TLS traffic exclusively from private LAN and Tailscale/WireGuard mesh VPN."

# Explicitly block Public profile
New-NetFirewallRule `
    -DisplayName $ruleBlock `
    -Direction Inbound `
    -Action Block `
    -Protocol TCP `
    -LocalPort $Port `
    -Profile Public `
    -Description "Explicitly blocks JARVIS Companion port from public untrusted networks."

# Register HTTP.sys URLACL for standard-user LAN/VPN binding on port $Port
netsh http delete urlacl url="http://+:$Port/" 2>$null | Out-Null
netsh http add urlacl url="http://+:$Port/" user=Everyone | Out-Null

Write-Host "Firewall hardening and standard-user URLACL complete. Public internet access to port $Port is blocked."
