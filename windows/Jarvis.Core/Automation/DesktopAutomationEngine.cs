using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Text.Json;
using Jarvis.Core.Models;
using Jarvis.Core.Security;
using Jarvis.Core.Storage;
using Jarvis.Core.SystemIntel;

namespace Jarvis.Core.Automation;

/// <summary>
/// Typed, permission-controlled Windows desktop automation engine.
/// Enforces strict application & folder allowlists. Zero arbitrary shell execution.
/// </summary>
public sealed class DesktopAutomationEngine
{
    private readonly AccessControlEngine _accessControl;
    private readonly JarvisDatabase _database;
    private readonly HardwareDetector _hardwareDetector;

    private readonly Dictionary<string, string> _allowedFolders;

    private static readonly Dictionary<string, (string ProcessName, string LaunchTarget)> AllowedApps =
        new(StringComparer.OrdinalIgnoreCase)
        {
            ["chrome"] = ("chrome", "chrome.exe"),
            ["edge"] = ("msedge", "msedge.exe"),
            ["notepad"] = ("notepad", "notepad.exe"),
            ["calculator"] = ("CalculatorApp", "calc.exe"),
            ["explorer"] = ("explorer", "explorer.exe"),
            ["vscode"] = ("Code", "code"),
            ["antigravity"] = ("Antigravity", Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "antigravity", "Antigravity.exe")),
            ["spotify"] = ("Spotify", "spotify:"),
            ["settings"] = ("SystemSettings", "ms-settings:"),
            ["taskmanager"] = ("Taskmgr", "taskmgr.exe"),
            ["whatsapp"] = ("chrome", "https://web.whatsapp.com"),
            ["gmail"] = ("chrome", "https://mail.google.com"),
            ["chatgpt"] = ("chrome", "https://chatgpt.com"),
            ["youtube"] = ("chrome", "https://www.youtube.com"),
            ["github"] = ("chrome", "https://github.com"),
            ["drive"] = ("chrome", "https://drive.google.com"),
            ["maps"] = ("chrome", "https://maps.google.com"),
            ["instagram"] = ("chrome", "https://www.instagram.com"),
            ["linkedin"] = ("chrome", "https://www.linkedin.com")
        };

    [DllImport("user32.dll")]
    private static extern bool LockWorkStation();

    [DllImport("user32.dll")]
    private static extern bool ExitWindowsEx(uint uFlags, uint dwReason);

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    private static extern bool AllowSetForegroundWindow(int dwProcessId);

    [DllImport("user32.dll")]
    private static extern void SwitchToThisWindow(IntPtr hWnd, bool fAltTab);

    private static void FocusLaunchedWindowAsync(params string[] processNames)
    {
        _ = Task.Run(async () =>
        {
            try
            {
                AllowSetForegroundWindow(-1); // ASFW_ANY
                for (int attempt = 0; attempt < 8; attempt++)
                {
                    await Task.Delay(350);
                    foreach (string name in processNames)
                    {
                        var proc = Process.GetProcessesByName(name)
                            .FirstOrDefault(p => p.MainWindowHandle != IntPtr.Zero);
                        if (proc is not null)
                        {
                            IntPtr hWnd = proc.MainWindowHandle;
                            ShowWindow(hWnd, 9); // SW_RESTORE
                            SwitchToThisWindow(hWnd, true);
                            SetForegroundWindow(hWnd);
                            return;
                        }
                    }
                }
            }
            catch { }
        });
    }

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    private static extern bool MessageBeep(uint uType);

    private const byte VK_VOLUME_MUTE = 0xAD;
    private const byte VK_VOLUME_DOWN = 0xAE;
    private const byte VK_VOLUME_UP = 0xAF;
    private const byte VK_MEDIA_NEXT_TRACK = 0xB0;
    private const byte VK_MEDIA_PREV_TRACK = 0xB1;
    private const byte VK_MEDIA_STOP = 0xB2;
    private const byte VK_MEDIA_PLAY_PAUSE = 0xB3;
    private const byte VK_LEFT = 0x25;
    private const byte VK_RIGHT = 0x27;
    private const byte VK_F5 = 0x74;
    private const byte VK_ESCAPE = 0x1B;
    private const byte VK_B = 0x42;
    private const uint KEYEVENTF_KEYUP = 0x0002;

    public DesktopAutomationEngine(
        AccessControlEngine accessControl,
        JarvisDatabase database,
        HardwareDetector hardwareDetector)
    {
        _accessControl = accessControl;
        _database = database;
        _hardwareDetector = hardwareDetector;

        string userProfile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        string jarvisNotes = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments), "JARVIS_Notes");
        Directory.CreateDirectory(jarvisNotes);

        _allowedFolders = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["documents"] = Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments),
            ["downloads"] = Path.Combine(userProfile, "Downloads"),
            ["desktop"] = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
            ["pictures"] = Environment.GetFolderPath(Environment.SpecialFolder.MyPictures),
            ["notes"] = jarvisNotes
        };
    }

    public IReadOnlyDictionary<string, string> AllowedFolders => _allowedFolders;
    public IReadOnlyCollection<string> AllowedAppAliases => AllowedApps.Keys;

    /// <summary>
    /// Validates and resolves a path strictly inside an allowlisted directory.
    /// Prevents path traversal (e.g., ..\..\Windows\System32).
    /// </summary>
    public string ResolveSafePath(string folderAlias, string? relativeSubPath = null)
    {
        if (!_allowedFolders.TryGetValue(folderAlias, out string? root))
            throw new UnauthorizedAccessException($"Folder alias '{folderAlias}' is not in the JARVIS allowlist.");

        string fullRoot = Path.GetFullPath(root);
        if (string.IsNullOrWhiteSpace(relativeSubPath))
            return fullRoot;

        string candidate = Path.GetFullPath(Path.Combine(fullRoot, relativeSubPath));
        string rootWithSep = fullRoot.EndsWith(Path.DirectorySeparatorChar)
            ? fullRoot
            : fullRoot + Path.DirectorySeparatorChar;

        if (!candidate.Equals(fullRoot, StringComparison.OrdinalIgnoreCase)
            && !candidate.StartsWith(rootWithSep, StringComparison.OrdinalIgnoreCase))
        {
            throw new UnauthorizedAccessException("Path traversal attempt blocked by JARVIS Security Engine.");
        }

        return candidate;
    }

    public async Task<CommandResponse> ExecuteAsync(
        CommandRequest request,
        string sourceDevice,
        bool isRemoteRequest,
        Func<string, Task<string>>? localSummarizer = null)
    {
        var (allowed, requiresConfirmation, confirmToken, reason) =
            _accessControl.AuthorizeCommand(request, isRemoteRequest);

        PermissionCategory category = _accessControl.IsKnownCommand(request.Action)
            ? _accessControl.GetCategory(request.Action)
            : PermissionCategory.CategoryD_SensitiveActions;

        if (!allowed)
        {
            _database.LogActivity(sourceDevice, request.Action, category, false, reason);
            return new CommandResponse(
                CommandId: request.CommandId,
                Success: false,
                Message: reason,
                RequiresConfirmation: requiresConfirmation,
                ConfirmationToken: confirmToken,
                Category: category
            );
        }

        try
        {
            CommandResponse response = request.Action.ToLowerInvariant() switch
            {
                "system.status" => HandleSystemStatus(request),
                "system.battery" => HandleBattery(request),
                "system.storage" => HandleStorage(request),
                "system.network" => HandleNetwork(request),
                "system.hardware" => HandleHardware(request),
                "app.open" => HandleAppOpen(request),
                "app.close" => HandleAppClose(request),
                "app.switch" => HandleAppSwitch(request),
                "device.lock" => HandleLockWindows(request),
                "device.unlock" => new CommandResponse(request.CommandId, false, "Windows security does not permit remotely unlocking a locked screen. Unlock with your PIN or Windows Hello, and JARVIS will execute your commands immediately."),
                "device.ring" => HandleRingLaptop(request),
                "media.control" => HandleMediaControl(request),
                "media.volume" => HandleVolumeControl(request),
                "presentation.control" => HandlePresentationControl(request),
                "browser.open_url" => HandleOpenUrl(request),
                "browser.search" => HandleWebSearch(request),
                "browser.chatgpt" => HandleChatGptPrompt(request),
                "youtube.play" => HandleYouTubePlay(request),
                "maps.route" => HandleMapsRoute(request),
                "calendar.create" => HandleCalendarCreate(request),
                "files.list" => HandleListFiles(request),
                "files.search" => HandleSearchFiles(request),
                "files.read" => HandleReadFile(request),
                "files.summarize" => await HandleSummarizeFileAsync(request, localSummarizer),
                "files.create_note" => HandleCreateNote(request),
                "files.open" => HandleOpenFile(request),
                "files.delete" => HandleDeleteFileOrFolder(request),
                "handoff.send" => HandleHandoffSend(request),
                "screen.capture" => HandleScreenshot(request),
                "power.logout" => HandlePowerAction(request, "logout"),
                "power.restart" => HandlePowerAction(request, "restart"),
                "power.shutdown" => HandlePowerAction(request, "shutdown"),
                "security.lockdown" => HandleLockdown(request, sourceDevice),
                _ => new CommandResponse(request.CommandId, false, $"Unsupported action '{request.Action}'.", Category: category)
            };

            _database.LogActivity(sourceDevice, request.Action, category, response.Success, response.Message);
            return response with { Category = category };
        }
        catch (UnauthorizedAccessException uex)
        {
            _database.LogActivity(sourceDevice, request.Action, category, false, uex.Message);
            return new CommandResponse(request.CommandId, false, uex.Message, Category: category);
        }
        catch (Exception ex)
        {
            _database.LogActivity(sourceDevice, request.Action, category, false, $"Error: {ex.Message}");
            return new CommandResponse(request.CommandId, false, $"Action failed: {ex.Message}", Category: category);
        }
    }

    private CommandResponse HandleSystemStatus(CommandRequest req)
    {
        var hw = _hardwareDetector.Detect();
        var (hasBat, pct, charging) = HardwareDetector.GetBatteryStatus();
        var payload = new
        {
            MachineName = Environment.MachineName,
            Os = hw.OsCaption,
            BatteryPercent = pct,
            IsCharging = charging,
            TotalRamGb = hw.TotalRamGb,
            DiskFreeGb = hw.SystemDriveFreeGb,
            LanIp = hw.LanIpAddress,
            VpnIp = hw.VpnIpAddress,
            VpnProvider = hw.VpnProvider,
            UptimeMinutes = Math.Round(Environment.TickCount64 / 60000.0, 1)
        };
        string batText = hasBat && pct.HasValue ? $"Battery {pct}% ({(charging == true ? "Charging" : "On Battery")})" : "Desktop/AC Power";
        return new CommandResponse(
            req.CommandId,
            true,
            $"{Environment.MachineName} is online. {batText}, {hw.SystemDriveFreeGb} GB free disk.",
            JsonSerializer.Serialize(payload));
    }

    private CommandResponse HandleBattery(CommandRequest req)
    {
        var (hasBat, pct, charging) = HardwareDetector.GetBatteryStatus();
        if (!hasBat || !pct.HasValue)
            return new CommandResponse(req.CommandId, true, "This Windows device is running on AC power (no battery detected).");

        string state = charging == true ? "charging" : "discharging";
        return new CommandResponse(
            req.CommandId,
            true,
            $"Laptop battery is at {pct}% ({state}).",
            JsonSerializer.Serialize(new { BatteryPercent = pct, IsCharging = charging }));
    }

    private CommandResponse HandleStorage(CommandRequest req)
    {
        var drives = DriveInfo.GetDrives()
            .Where(d => d.IsReady)
            .Select(d => new
            {
                d.Name,
                FreeGb = Math.Round(d.AvailableFreeSpace / (1024.0 * 1024.0 * 1024.0), 2),
                TotalGb = Math.Round(d.TotalSize / (1024.0 * 1024.0 * 1024.0), 2)
            }).ToList();

        string summary = string.Join(", ", drives.Select(d => $"{d.Name} {d.FreeGb}/{d.TotalGb} GB free"));
        return new CommandResponse(req.CommandId, true, $"Storage: {summary}", JsonSerializer.Serialize(drives));
    }

    private CommandResponse HandleNetwork(CommandRequest req)
    {
        var (lan, vpn, vpnProvider) = HardwareDetector.DetectNetworkEndpoints();
        string msg = $"LAN: {lan ?? "Disconnected"} | Private VPN: {(vpn is not null ? $"{vpn} ({vpnProvider})" : "Not connected")}";
        return new CommandResponse(req.CommandId, true, msg, JsonSerializer.Serialize(new { lan, vpn, vpnProvider }));
    }

    private CommandResponse HandleHardware(CommandRequest req)
    {
        var hw = _hardwareDetector.Detect();
        return new CommandResponse(
            req.CommandId,
            true,
            $"{hw.ProcessorName}, {hw.TotalRamGb} GB RAM, {hw.GpuName}. Recommended Local AI: {hw.RecommendedOllamaModel}.",
            JsonSerializer.Serialize(hw));
    }

    private CommandResponse HandleAppOpen(CommandRequest req)
    {
        string app = req.Parameters.GetValueOrDefault("app", "").Trim().ToLowerInvariant();
        if (!AllowedApps.TryGetValue(app, out var target))
            return new CommandResponse(req.CommandId, false, $"Application '{app}' is not in the JARVIS allowlist. Allowed: {string.Join(", ", AllowedApps.Keys)}.");

        Process.Start(new ProcessStartInfo { FileName = target.LaunchTarget, UseShellExecute = true });
        if (target.LaunchTarget.StartsWith("http", StringComparison.OrdinalIgnoreCase))
            FocusLaunchedWindowAsync("chrome", "msedge", "brave", "firefox");
        else
            FocusLaunchedWindowAsync(target.ProcessName);
        return new CommandResponse(req.CommandId, true, $"Opened {app} on Windows.");
    }

    private CommandResponse HandleAppClose(CommandRequest req)
    {
        string app = req.Parameters.GetValueOrDefault("app", "").Trim().ToLowerInvariant();
        if (!AllowedApps.TryGetValue(app, out var target))
            return new CommandResponse(req.CommandId, false, $"Application '{app}' is not in the JARVIS allowlist.");

        var procs = Process.GetProcessesByName(target.ProcessName);
        if (procs.Length == 0)
            return new CommandResponse(req.CommandId, true, $"{app} is not currently running.");

        foreach (var p in procs)
        {
            if (!p.CloseMainWindow())
            {
                // Do not force-kill Explorer
                if (!target.ProcessName.Equals("explorer", StringComparison.OrdinalIgnoreCase))
                    p.Kill();
            }
        }
        return new CommandResponse(req.CommandId, true, $"Closed {app} ({procs.Length} process(es)).");
    }

    private CommandResponse HandleAppSwitch(CommandRequest req)
    {
        string app = req.Parameters.GetValueOrDefault("app", "").Trim().ToLowerInvariant();
        if (!AllowedApps.TryGetValue(app, out var target))
            return new CommandResponse(req.CommandId, false, $"Application '{app}' is not in the JARVIS allowlist.");

        var proc = Process.GetProcessesByName(target.ProcessName).FirstOrDefault(p => p.MainWindowHandle != IntPtr.Zero);
        if (proc is null)
            return new CommandResponse(req.CommandId, false, $"{app} has no active window to focus.");

        ShowWindow(proc.MainWindowHandle, 9); // SW_RESTORE
        SetForegroundWindow(proc.MainWindowHandle);
        return new CommandResponse(req.CommandId, true, $"Switched focus to {app}.");
    }

    private CommandResponse HandleLockWindows(CommandRequest req)
    {
        LockWorkStation();
        return new CommandResponse(req.CommandId, true, "Windows workstation locked.");
    }

    private CommandResponse HandleRingLaptop(CommandRequest req)
    {
        Task.Run(() =>
        {
            for (int i = 0; i < 4; i++)
            {
                MessageBeep(0x00000030); // MB_ICONEXCLAMATION
                Console.Beep(1200, 300);
                Thread.Sleep(250);
            }
        });
        return new CommandResponse(req.CommandId, true, "Authorized Find My Laptop alert tone played.");
    }

    private CommandResponse HandleMediaControl(CommandRequest req)
    {
        string op = req.Parameters.GetValueOrDefault("operation", "play_pause").ToLowerInvariant();
        byte vk = op switch
        {
            "play" or "pause" or "play_pause" => VK_MEDIA_PLAY_PAUSE,
            "next" => VK_MEDIA_NEXT_TRACK,
            "previous" or "prev" => VK_MEDIA_PREV_TRACK,
            "stop" => VK_MEDIA_STOP,
            _ => (byte)0
        };
        if (vk == 0) return new CommandResponse(req.CommandId, false, $"Unknown media operation '{op}'.");
        SendVirtualKey(vk);
        return new CommandResponse(req.CommandId, true, $"Media command '{op}' sent.");
    }

    private CommandResponse HandleVolumeControl(CommandRequest req)
    {
        string op = req.Parameters.GetValueOrDefault("operation", "up").ToLowerInvariant();
        int steps = int.TryParse(req.Parameters.GetValueOrDefault("steps", "3"), out int s) ? Math.Clamp(s, 1, 20) : 3;

        if (op == "mute")
        {
            SendVirtualKey(VK_VOLUME_MUTE);
            return new CommandResponse(req.CommandId, true, "Toggled system mute.");
        }

        byte vk = op == "down" ? VK_VOLUME_DOWN : VK_VOLUME_UP;
        for (int i = 0; i < steps; i++) SendVirtualKey(vk);
        return new CommandResponse(req.CommandId, true, $"Adjusted volume {op} ({steps} steps).");
    }

    private CommandResponse HandlePresentationControl(CommandRequest req)
    {
        string op = req.Parameters.GetValueOrDefault("operation", "next").ToLowerInvariant();
        byte vk = op switch
        {
            "next" or "forward" => VK_RIGHT,
            "prev" or "previous" or "back" => VK_LEFT,
            "start" => VK_F5,
            "end" or "stop" or "exit" => VK_ESCAPE,
            "black" or "blank" => VK_B,
            _ => (byte)0
        };
        if (vk == 0) return new CommandResponse(req.CommandId, false, $"Unknown presentation command '{op}'.");
        SendVirtualKey(vk);
        return new CommandResponse(req.CommandId, true, $"Presentation command '{op}' executed on laptop.");
    }

    private CommandResponse HandleOpenUrl(CommandRequest req)
    {
        string url = req.Parameters.GetValueOrDefault("url", "").Trim();
        if (!Uri.TryCreate(url, UriKind.Absolute, out Uri? uri) || (uri.Scheme != Uri.UriSchemeHttps && uri.Scheme != Uri.UriSchemeHttp))
            return new CommandResponse(req.CommandId, false, "Only valid http:// or https:// URLs are permitted.");

        Process.Start(new ProcessStartInfo { FileName = uri.ToString(), UseShellExecute = true });
        return new CommandResponse(req.CommandId, true, $"Opened {uri.Host} in browser.");
    }

    private CommandResponse HandleWebSearch(CommandRequest req)
    {
        string query = req.Parameters.GetValueOrDefault("query", "").Trim();
        if (string.IsNullOrWhiteSpace(query))
            return new CommandResponse(req.CommandId, false, "Search query cannot be empty.");

        string url = $"https://www.google.com/search?q={Uri.EscapeDataString(query)}";
        Process.Start(new ProcessStartInfo { FileName = url, UseShellExecute = true });
        return new CommandResponse(req.CommandId, true, $"Opened web search for '{query}' on Windows.");
    }

    private CommandResponse HandleChatGptPrompt(CommandRequest req)
    {
        string prompt = req.Parameters.GetValueOrDefault("prompt", "").Trim();
        string url = string.IsNullOrWhiteSpace(prompt)
            ? "https://chatgpt.com/"
            : $"https://chatgpt.com/?q={Uri.EscapeDataString(prompt)}";
        Process.Start(new ProcessStartInfo { FileName = url, UseShellExecute = true });
        FocusLaunchedWindowAsync("chrome", "msedge", "brave", "firefox");
        string msg = string.IsNullOrWhiteSpace(prompt)
            ? "Opened ChatGPT in your laptop browser."
            : $"Opened ChatGPT on laptop with prompt: \"{prompt}\".";
        return new CommandResponse(req.CommandId, true, msg);
    }

    private CommandResponse HandleYouTubePlay(CommandRequest req)
    {
        string query = req.Parameters.GetValueOrDefault("query", "").Trim();
        string url = string.IsNullOrWhiteSpace(query)
            ? "https://www.youtube.com/"
            : $"https://www.youtube.com/results?search_query={Uri.EscapeDataString(query)}";
        Process.Start(new ProcessStartInfo { FileName = url, UseShellExecute = true });
        FocusLaunchedWindowAsync("chrome", "msedge", "brave", "firefox");
        return new CommandResponse(req.CommandId, true, string.IsNullOrWhiteSpace(query)
            ? "Opened YouTube on Windows."
            : $"Opened YouTube for '{query}' on Windows.");
    }

    private CommandResponse HandleMapsRoute(CommandRequest req)
    {
        string dest = req.Parameters.GetValueOrDefault("destination", "").Trim();
        if (string.IsNullOrWhiteSpace(dest))
            return new CommandResponse(req.CommandId, false, "Please specify a destination for directions.");
        string url = $"https://www.google.com/maps/dir/?api=1&destination={Uri.EscapeDataString(dest)}";
        Process.Start(new ProcessStartInfo { FileName = url, UseShellExecute = true });
        FocusLaunchedWindowAsync("chrome", "msedge", "brave", "firefox");
        return new CommandResponse(req.CommandId, true, $"Opened route to '{dest}' in Google Maps.");
    }

    private CommandResponse HandleCalendarCreate(CommandRequest req)
    {
        string title = req.Parameters.GetValueOrDefault("title", "JARVIS Scheduled Event").Trim();
        string url = $"https://calendar.google.com/calendar/render?action=TEMPLATE&text={Uri.EscapeDataString(title)}";
        Process.Start(new ProcessStartInfo { FileName = url, UseShellExecute = true });
        FocusLaunchedWindowAsync("chrome", "msedge", "brave", "firefox");
        return new CommandResponse(req.CommandId, true, $"Opened Google Calendar to block '{title}'.");
    }

    private CommandResponse HandleListFiles(CommandRequest req)
    {
        string folder = req.Parameters.GetValueOrDefault("folder", "downloads");
        string path = ResolveSafePath(folder);
        var files = Directory.EnumerateFiles(path)
            .Select(f => new FileInfo(f))
            .OrderByDescending(f => f.LastWriteTimeUtc)
            .Take(30)
            .Select(f => new { f.Name, f.Length, LastWriteUtc = f.LastWriteTimeUtc })
            .ToList();

        return new CommandResponse(req.CommandId, true, $"Found {files.Count} recent files in {folder}.", JsonSerializer.Serialize(files));
    }

    private CommandResponse HandleSearchFiles(CommandRequest req)
    {
        string folder = req.Parameters.GetValueOrDefault("folder", "all");
        string query = req.Parameters.GetValueOrDefault("query", req.Parameters.GetValueOrDefault("pattern", "")).Trim();
        var results = SearchAllowlistedEntries(folder, query, maxResults: 25);

        if (results.Count == 0)
            return new CommandResponse(req.CommandId, true, $"No matching folders or files found for '{query}' in allowlisted directories.", "[]");

        string preview = string.Join("\n", results.Take(8).Select(r => $"• [{r.Kind}] [{r.FolderAlias}] {r.RelativePath}"));
        return new CommandResponse(
            req.CommandId,
            true,
            $"Found {results.Count} match(es) for '{query}':\n{preview}",
            JsonSerializer.Serialize(results));
    }

    private sealed record AllowlistedSearchHit(string Kind, string FolderAlias, string Name, string RelativePath, string FullPath, long SizeBytes);

    private List<AllowlistedSearchHit> SearchAllowlistedEntries(string folderAlias, string query, int maxResults = 25)
    {
        string cleanQuery = query.Trim('*', ' ');
        var roots = folderAlias.Equals("all", StringComparison.OrdinalIgnoreCase)
            ? _allowedFolders.ToList()
            : _allowedFolders.Where(kv => kv.Key.Equals(folderAlias, StringComparison.OrdinalIgnoreCase)).ToList();

        var hits = new List<AllowlistedSearchHit>();
        var enumOpts = new EnumerationOptions { IgnoreInaccessible = true, RecurseSubdirectories = true, MaxRecursionDepth = 3 };

        foreach (var kv in roots)
        {
            if (!Directory.Exists(kv.Value)) continue;
            try
            {
                // Search folders first
                foreach (string dir in Directory.EnumerateDirectories(kv.Value, "*", enumOpts))
                {
                    string name = Path.GetFileName(dir);
                    if (string.IsNullOrEmpty(cleanQuery) || name.Contains(cleanQuery, StringComparison.OrdinalIgnoreCase))
                    {
                        string rel = Path.GetRelativePath(kv.Value, dir).Replace('\\', '/');
                        hits.Add(new AllowlistedSearchHit("Folder", kv.Key, name, rel, dir, 0));
                        if (hits.Count >= maxResults) return hits;
                    }
                }
                // Then search files
                foreach (string file in Directory.EnumerateFiles(kv.Value, "*", enumOpts))
                {
                    string name = Path.GetFileName(file);
                    if (name.EndsWith(".jarvispart", StringComparison.OrdinalIgnoreCase)) continue;
                    if (string.IsNullOrEmpty(cleanQuery) || name.Contains(cleanQuery, StringComparison.OrdinalIgnoreCase))
                    {
                        string rel = Path.GetRelativePath(kv.Value, file).Replace('\\', '/');
                        long len = 0;
                        try { len = new FileInfo(file).Length; } catch { }
                        hits.Add(new AllowlistedSearchHit("File", kv.Key, name, rel, file, len));
                        if (hits.Count >= maxResults) return hits;
                    }
                }
            }
            catch { }
        }
        return hits;
    }

    private CommandResponse HandleReadFile(CommandRequest req)
    {
        string folder = req.Parameters.GetValueOrDefault("folder", "documents");
        string fileName = req.Parameters.GetValueOrDefault("file", "");
        string safePath = ResolveSafePath(folder, fileName);
        if (!File.Exists(safePath))
            return new CommandResponse(req.CommandId, false, $"File '{fileName}' not found in {folder}.");

        var fi = new FileInfo(safePath);
        if (fi.Length > 512 * 1024)
            return new CommandResponse(req.CommandId, false, "File exceeds 512 KB inline read limit. Use secure file transfer instead.");

        string text = File.ReadAllText(safePath);
        return new CommandResponse(req.CommandId, true, $"Read {fileName} ({text.Length} chars).", JsonSerializer.Serialize(new { fileName, content = text }));
    }

    private async Task<CommandResponse> HandleSummarizeFileAsync(CommandRequest req, Func<string, Task<string>>? summarizer)
    {
        var readRes = HandleReadFile(req);
        if (!readRes.Success || readRes.DataJson is null) return readRes;

        using var doc = JsonDocument.Parse(readRes.DataJson);
        string content = doc.RootElement.GetProperty("content").GetString() ?? "";
        if (summarizer is not null)
        {
            string summary = await summarizer(content);
            return new CommandResponse(req.CommandId, true, summary);
        }

        string fallback = content.Length <= 400 ? content : content[..400] + "...";
        return new CommandResponse(req.CommandId, true, $"Local excerpt: {fallback}");
    }

    private CommandResponse HandleCreateNote(CommandRequest req)
    {
        string title = req.Parameters.GetValueOrDefault("title", $"Jarvis_Note_{DateTime.Now:yyyyMMdd_HHmmss}");
        string content = req.Parameters.GetValueOrDefault("content", "");
        string safeName = string.Concat(title.Where(c => char.IsLetterOrDigit(c) || c == '_' || c == '-' || c == ' ')).Trim();
        if (string.IsNullOrWhiteSpace(safeName)) safeName = $"Note_{DateTime.Now:yyyyMMdd_HHmmss}";
        if (!safeName.EndsWith(".md", StringComparison.OrdinalIgnoreCase) && !safeName.EndsWith(".txt", StringComparison.OrdinalIgnoreCase))
            safeName += ".md";

        string safePath = ResolveSafePath("notes", safeName);
        File.WriteAllText(safePath, $"# {title}\n\nCreated by JARVIS on {DateTime.Now:f}\n\n{content}\n");
        return new CommandResponse(req.CommandId, true, $"Created note '{safeName}' in JARVIS_Notes.", JsonSerializer.Serialize(new { path = safePath }));
    }

    private CommandResponse HandleOpenFile(CommandRequest req)
    {
        string folder = req.Parameters.GetValueOrDefault("folder", "all");
        string file = req.Parameters.GetValueOrDefault("file", req.Parameters.GetValueOrDefault("query", "")).Trim();

        if (file.Equals("latest_pdf", StringComparison.OrdinalIgnoreCase))
        {
            string dir = ResolveSafePath(folder.Equals("all", StringComparison.OrdinalIgnoreCase) ? "downloads" : folder);
            var latest = Directory.EnumerateFiles(dir, "*.pdf")
                .Select(f => new FileInfo(f))
                .OrderByDescending(f => f.LastWriteTimeUtc)
                .FirstOrDefault();
            if (latest is null)
                return new CommandResponse(req.CommandId, false, $"No PDF files found in {folder}.");
            Process.Start(new ProcessStartInfo { FileName = latest.FullName, UseShellExecute = true });
            return new CommandResponse(req.CommandId, true, $"Opened latest PDF '{latest.Name}' from {folder}.");
        }

        // Direct allowlisted root open (e.g. folder="downloads", file="")
        if (!folder.Equals("all", StringComparison.OrdinalIgnoreCase))
        {
            string safePath = ResolveSafePath(folder, file);
            if (File.Exists(safePath) || Directory.Exists(safePath))
            {
                Process.Start(new ProcessStartInfo { FileName = safePath, UseShellExecute = true });
                return new CommandResponse(req.CommandId, true, $"Opened '{(string.IsNullOrEmpty(file) ? folder : file)}'.");
            }
        }

        // Fallback: search allowlisted roots for a matching folder or file by name
        if (!string.IsNullOrWhiteSpace(file))
        {
            if (_allowedFolders.TryGetValue(file.ToLowerInvariant(), out string? directRoot) && Directory.Exists(directRoot))
            {
                Process.Start(new ProcessStartInfo { FileName = directRoot, UseShellExecute = true });
                return new CommandResponse(req.CommandId, true, $"Opened allowlisted folder '{file}'.");
            }
            var hit = SearchAllowlistedEntries(folder, file, maxResults: 1).FirstOrDefault();
            if (hit is not null)
            {
                Process.Start(new ProcessStartInfo { FileName = hit.FullPath, UseShellExecute = true });
                return new CommandResponse(req.CommandId, true, $"Opened {hit.Kind.ToLowerInvariant()} '{hit.Name}' ({hit.FolderAlias}/{hit.RelativePath}).");
            }
        }

        return new CommandResponse(req.CommandId, false, $"Could not find '{file}' in any allowlisted folder (Desktop, Documents, Downloads, Pictures, Notes).");
    }

    private CommandResponse HandleDeleteFileOrFolder(CommandRequest req)
    {
        string folder = req.Parameters.GetValueOrDefault("folder", "all");
        string target = req.Parameters.GetValueOrDefault("file", req.Parameters.GetValueOrDefault("query", "")).Trim();
        if (string.IsNullOrWhiteSpace(target))
            return new CommandResponse(req.CommandId, false, "Specify the exact allowlisted file or subfolder name to delete.");

        string? resolvedPath = null;
        string displayLabel = target;

        if (!folder.Equals("all", StringComparison.OrdinalIgnoreCase))
        {
            string candidate = ResolveSafePath(folder, target);
            if (File.Exists(candidate) || Directory.Exists(candidate))
            {
                resolvedPath = candidate;
                displayLabel = $"{folder}/{target}";
            }
        }

        if (resolvedPath is null)
        {
            var hit = SearchAllowlistedEntries(folder, target, maxResults: 1).FirstOrDefault();
            if (hit is not null)
            {
                resolvedPath = ResolveSafePath(hit.FolderAlias, hit.RelativePath);
                displayLabel = $"{hit.FolderAlias}/{hit.RelativePath}";
            }
        }

        if (resolvedPath is null)
            return new CommandResponse(req.CommandId, false, $"'{target}' was not found inside allowlisted folders.");

        // Strictly forbid deleting any allowlisted root directory itself (Desktop, Documents, Downloads, etc.)
        string normalizedTarget = Path.GetFullPath(resolvedPath).TrimEnd(Path.DirectorySeparatorChar);
        foreach (string root in _allowedFolders.Values)
        {
            if (string.Equals(normalizedTarget, Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar), StringComparison.OrdinalIgnoreCase))
                return new CommandResponse(req.CommandId, false, "Safety rule: cannot delete a root allowlisted folder itself.");
        }

        if (File.Exists(resolvedPath))
        {
            File.Delete(resolvedPath);
            return new CommandResponse(req.CommandId, true, $"Deleted file '{displayLabel}'.");
        }
        if (Directory.Exists(resolvedPath))
        {
            Directory.Delete(resolvedPath, recursive: true);
            return new CommandResponse(req.CommandId, true, $"Deleted folder '{displayLabel}'.");
        }

        return new CommandResponse(req.CommandId, false, $"'{displayLabel}' no longer exists.");
    }

    private CommandResponse HandleHandoffSend(CommandRequest req)
    {
        string content = req.Parameters.GetValueOrDefault("content", "").Trim();
        string title = req.Parameters.GetValueOrDefault("title", "Handoff from Phone").Trim();
        if (string.IsNullOrWhiteSpace(content))
            return new CommandResponse(req.CommandId, false, "Handoff content is empty.");

        if (Uri.TryCreate(content, UriKind.Absolute, out var uri) && (uri.Scheme == Uri.UriSchemeHttps || uri.Scheme == Uri.UriSchemeHttp))
        {
            Process.Start(new ProcessStartInfo { FileName = uri.ToString(), UseShellExecute = true });
            return new CommandResponse(req.CommandId, true, $"Opened handoff link on laptop: {uri}");
        }

        string safeName = $"Handoff_{DateTime.Now:yyyyMMdd_HHmmss}.md";
        string safePath = ResolveSafePath("notes", safeName);
        File.WriteAllText(safePath, $"# {title}\n\nReceived via J.A.R.V.I.S. Handoff on {DateTime.Now:f}\n\n{content}\n");
        return new CommandResponse(req.CommandId, true, $"Saved handoff note '{safeName}' in JARVIS_Notes.", JsonSerializer.Serialize(new { path = safePath, fileName = safeName }));
    }

    private CommandResponse HandleScreenshot(CommandRequest req)
    {
        int left = GetSystemMetrics(76);   // SM_XVIRTUALSCREEN
        int top = GetSystemMetrics(77);    // SM_YVIRTUALSCREEN
        int width = GetSystemMetrics(78);  // SM_CXVIRTUALSCREEN
        int height = GetSystemMetrics(79); // SM_CYVIRTUALSCREEN
        if (width <= 0) width = 1920;
        if (height <= 0) height = 1080;

        using var bmp = new Bitmap(width, height);
        using (var g = Graphics.FromImage(bmp))
        {
            g.CopyFromScreen(left, top, 0, 0, new Size(width, height));
        }

        using var ms = new MemoryStream();
        bmp.Save(ms, ImageFormat.Png);
        string b64 = Convert.ToBase64String(ms.ToArray());
        return new CommandResponse(req.CommandId, true, $"Captured authorized screenshot ({width}x{height}).", JsonSerializer.Serialize(new { width, height, pngBase64 = b64 }));
    }

    private CommandResponse HandlePowerAction(CommandRequest req, string powerOp)
    {
        switch (powerOp)
        {
            case "logout":
                ExitWindowsEx(0, 0);
                return new CommandResponse(req.CommandId, true, "Windows log out initiated.");
            case "restart":
                Process.Start(new ProcessStartInfo("shutdown.exe", "/r /t 5 /c \"JARVIS confirmed restart\"") { CreateNoWindow = true, UseShellExecute = false });
                return new CommandResponse(req.CommandId, true, "Windows restart scheduled in 5 seconds.");
            case "shutdown":
                Process.Start(new ProcessStartInfo("shutdown.exe", "/s /t 5 /c \"JARVIS confirmed shutdown\"") { CreateNoWindow = true, UseShellExecute = false });
                return new CommandResponse(req.CommandId, true, "Windows shutdown scheduled in 5 seconds.");
            default:
                return new CommandResponse(req.CommandId, false, "Unknown power action.");
        }
    }

    private CommandResponse HandleLockdown(CommandRequest req, string sourceDevice)
    {
        _accessControl.TriggerEmergencyLockdown($"Emergency lockdown triggered by {sourceDevice}");
        return new CommandResponse(
            req.CommandId,
            true,
            "LOCKDOWN ACTIVE: All remote sessions revoked, remote commands paused, local functionality preserved. Owner authentication required to restore.");
    }

    private static void SendVirtualKey(byte vk)
    {
        keybd_event(vk, 0, 0, UIntPtr.Zero);
        keybd_event(vk, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
    }
}
