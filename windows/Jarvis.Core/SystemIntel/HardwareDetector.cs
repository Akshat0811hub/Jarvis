using System.Management;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using Jarvis.Core.Models;

namespace Jarvis.Core.SystemIntel;

/// <summary>
/// Dynamically inspects actual Windows laptop hardware (OS, CPU, RAM, GPU, Storage, Battery,
/// LAN & Tailscale/WireGuard VPN interfaces) and selects appropriate local AI models.
/// Never assumes hardware specifications.
/// </summary>
public sealed class HardwareDetector
{
    public HardwareProfile Detect()
    {
        string osCaption = Environment.OSVersion.ToString();
        string osVersion = Environment.OSVersion.Version.ToString();
        string arch = RuntimeInformation.OSArchitecture.ToString();
        string cpuName = "Unknown Processor";
        int physicalCores = Environment.ProcessorCount;
        int logicalProcessors = Environment.ProcessorCount;
        double totalRamGb = 0;
        string gpuName = "Unknown GPU";
        double gpuVramGb = 0;

        try
        {
            using var osSearcher = new ManagementObjectSearcher("SELECT Caption, Version, OSArchitecture FROM Win32_OperatingSystem");
            foreach (ManagementObject obj in osSearcher.Get())
            {
                osCaption = obj["Caption"]?.ToString()?.Trim() ?? osCaption;
                osVersion = obj["Version"]?.ToString()?.Trim() ?? osVersion;
                arch = obj["OSArchitecture"]?.ToString()?.Trim() ?? arch;
                break;
            }
        }
        catch { }

        try
        {
            using var cpuSearcher = new ManagementObjectSearcher("SELECT Name, NumberOfCores, NumberOfLogicalProcessors FROM Win32_Processor");
            foreach (ManagementObject obj in cpuSearcher.Get())
            {
                cpuName = obj["Name"]?.ToString()?.Trim() ?? cpuName;
                if (obj["NumberOfCores"] is not null) physicalCores = Convert.ToInt32(obj["NumberOfCores"]);
                if (obj["NumberOfLogicalProcessors"] is not null) logicalProcessors = Convert.ToInt32(obj["NumberOfLogicalProcessors"]);
                break;
            }
        }
        catch { }

        try
        {
            using var csSearcher = new ManagementObjectSearcher("SELECT TotalPhysicalMemory FROM Win32_ComputerSystem");
            foreach (ManagementObject obj in csSearcher.Get())
            {
                if (obj["TotalPhysicalMemory"] is not null)
                {
                    totalRamGb = Math.Round(Convert.ToDouble(obj["TotalPhysicalMemory"]) / (1024.0 * 1024.0 * 1024.0), 2);
                }
                break;
            }
        }
        catch { }

        try
        {
            using var gpuSearcher = new ManagementObjectSearcher("SELECT Name, AdapterRAM FROM Win32_VideoController");
            foreach (ManagementObject obj in gpuSearcher.Get())
            {
                string name = obj["Name"]?.ToString()?.Trim() ?? "Unknown GPU";
                double vram = obj["AdapterRAM"] is not null
                    ? Math.Round(Convert.ToDouble(obj["AdapterRAM"]) / (1024.0 * 1024.0 * 1024.0), 2)
                    : 0;
                if (vram >= gpuVramGb || gpuName == "Unknown GPU")
                {
                    gpuName = name;
                    gpuVramGb = vram;
                }
            }
        }
        catch { }

        double freeGb = 0;
        double totalDiskGb = 0;
        try
        {
            string sysRoot = Path.GetPathRoot(Environment.SystemDirectory) ?? "C:\\";
            var drive = new DriveInfo(sysRoot);
            if (drive.IsReady)
            {
                freeGb = Math.Round(drive.AvailableFreeSpace / (1024.0 * 1024.0 * 1024.0), 2);
                totalDiskGb = Math.Round(drive.TotalSize / (1024.0 * 1024.0 * 1024.0), 2);
            }
        }
        catch { }

        var (hasBattery, batteryPercent, _) = GetBatteryStatus();
        var (lanIp, vpnIp, vpnProvider) = DetectNetworkEndpoints();
        var (tier, ollamaModel, sttEngine) = SelectLocalAiProfile(totalRamGb, gpuVramGb);

        return new HardwareProfile(
            OsCaption: osCaption,
            OsVersion: osVersion,
            Architecture: arch,
            ProcessorName: cpuName,
            PhysicalCores: physicalCores,
            LogicalProcessors: logicalProcessors,
            TotalRamGb: totalRamGb,
            GpuName: gpuName,
            GpuVramGb: gpuVramGb,
            SystemDriveFreeGb: freeGb,
            SystemDriveTotalGb: totalDiskGb,
            HasBattery: hasBattery,
            BatteryPercent: batteryPercent,
            LanIpAddress: lanIp,
            VpnIpAddress: vpnIp,
            VpnProvider: vpnProvider,
            RecommendedAiTier: tier,
            RecommendedOllamaModel: ollamaModel,
            RecommendedSttEngine: sttEngine
        );
    }

    public static (bool HasBattery, int? Percent, bool? IsCharging) GetBatteryStatus()
    {
        try
        {
            using var searcher = new ManagementObjectSearcher("SELECT EstimatedChargeRemaining, BatteryStatus FROM Win32_Battery");
            foreach (ManagementObject obj in searcher.Get())
            {
                int? pct = obj["EstimatedChargeRemaining"] is not null
                    ? Convert.ToInt32(obj["EstimatedChargeRemaining"])
                    : null;
                int status = obj["BatteryStatus"] is not null ? Convert.ToInt32(obj["BatteryStatus"]) : 0;
                bool isCharging = status is 2 or 6 or 7 or 8 or 9;
                return (true, pct, isCharging);
            }
        }
        catch { }
        return (false, null, null);
    }

    public static (string? LanIp, string? VpnIp, string? VpnProvider) DetectNetworkEndpoints()
    {
        string? lanIp = null;
        string? vpnIp = null;
        string? vpnProvider = null;

        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up) continue;
                if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;

                string desc = (nic.Description + " " + nic.Name).ToLowerInvariant();
                var ipv4s = nic.GetIPProperties().UnicastAddresses
                    .Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork)
                    .Select(a => a.Address.ToString())
                    .ToList();

                foreach (string ip in ipv4s)
                {
                    if (ip.StartsWith("169.254.")) continue;

                    // Detect Tailscale CGNAT (100.64.0.0/10) or WireGuard interface
                    if (IsTailscaleIp(ip) || desc.Contains("tailscale"))
                    {
                        vpnIp = ip;
                        vpnProvider = "Tailscale (WireGuard)";
                    }
                    else if (desc.Contains("wireguard") || desc.Contains("wg"))
                    {
                        vpnIp = ip;
                        vpnProvider = "WireGuard";
                    }
                    else if (ip.StartsWith("192.168.") || ip.StartsWith("10.") || ip.StartsWith("172."))
                    {
                        bool hasGateway = nic.GetIPProperties().GatewayAddresses.Count > 0;
                        if (hasGateway || lanIp is null)
                        {
                            lanIp = ip;
                        }
                    }
                }
            }
        }
        catch { }

        return (lanIp, vpnIp, vpnProvider);
    }

    public static (string Tier, string OllamaModel, string SttEngine) SelectLocalAiProfile(double totalRamGb, double gpuVramGb)
    {
        if (totalRamGb >= 30 && gpuVramGb >= 10)
            return ("Tier 4: Workstation GPU", "qwen2.5:14b-instruct", "whisper-medium");
        if (totalRamGb >= 20 || gpuVramGb >= 6)
            return ("Tier 3: High Performance", "qwen2.5:7b-instruct", "whisper-small");
        if (totalRamGb >= 10)
            return ("Tier 2: Balanced CPU / Integrated GPU", "llama3.2:3b", "whisper-base / vosk-hi-en");
        return ("Tier 1: Lightweight CPU", "llama3.2:1b", "vosk-small / whisper-tiny");
    }

    private static bool IsTailscaleIp(string ip)
    {
        var parts = ip.Split('.');
        if (parts.Length != 4) return false;
        return int.TryParse(parts[0], out int a)
               && int.TryParse(parts[1], out int b)
               && a == 100 && b >= 64 && b <= 127;
    }
}
