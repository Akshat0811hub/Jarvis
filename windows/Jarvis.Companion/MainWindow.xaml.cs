using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Shapes;
using System.Windows.Threading;
using Jarvis.Core.AI;
using Jarvis.Core.Automation;
using Jarvis.Core.Location;
using Jarvis.Core.Models;
using Jarvis.Core.Networking;
using Jarvis.Core.Security;
using Jarvis.Core.Storage;
using Jarvis.Core.SystemIntel;
using Microsoft.Win32;
using Forms = System.Windows.Forms;

namespace Jarvis.Companion;

public partial class MainWindow : Window
{
    private readonly DpapiSecretStore _secretStore;
    private readonly JarvisDatabase _database;
    private readonly DeviceIdentityManager _identityManager;
    private readonly AccessControlEngine _accessControl;
    private readonly HardwareDetector _hardwareDetector;
    private readonly WindowsLocationService _locationService;
    private readonly DesktopAutomationEngine _automationEngine;
    private readonly DailyAutomationHub _automationHub;
    private readonly LocalAiEngine _aiEngine;
    private readonly JarvisMeshServer _meshServer;

    private readonly HardwareProfile _hardwareProfile;
    private DeviceLocationReport? _lastLaptopLocation;
    private DeviceLocationReport? _lastPhoneLocation;
    private Forms.NotifyIcon? _trayIcon;
    private readonly DispatcherTimer _pulseTimer;
    private double _pulsePos;
    private bool _lostDeviceMode;
    private bool _trayHintShown;
    private HwndSource? _hwndSource;
    private const int HotkeyId = 0x4A56; // 'JV' -> Ctrl+Alt+J
    private const int WmHotkey = 0x0312;

    [DllImport("user32.dll")]
    private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

    [DllImport("user32.dll")]
    private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

    public MainWindow()
    {
        InitializeComponent();

        string appData = System.IO.Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "ProjectJARVIS");

        _secretStore = new DpapiSecretStore(appData);
        _database = new JarvisDatabase(appData, _secretStore);
        _identityManager = new DeviceIdentityManager(_secretStore);
        _accessControl = new AccessControlEngine(_secretStore);
        _hardwareDetector = new HardwareDetector();
        _hardwareProfile = _hardwareDetector.Detect();

        _locationService = new WindowsLocationService(
            _identityManager.LocalIdentity.DeviceId,
            _identityManager.LocalIdentity.DeviceName,
            _database,
            _secretStore);

        _automationEngine = new DesktopAutomationEngine(_accessControl, _database, _hardwareDetector);
        _automationHub = new DailyAutomationHub(_secretStore, _database);
        _aiEngine = new LocalAiEngine
        {
            ActiveLocalModel = _hardwareProfile.RecommendedOllamaModel,
            SpeakResponses = _accessControl.SpeakResponsesPreference
        };
        _meshServer = new JarvisMeshServer(
            _identityManager,
            _accessControl,
            _database,
            _automationEngine,
            _locationService,
            _aiEngine,
            port: 8443);

        _meshServer.OnPairingApprovalRequested = HandlePairingApprovalAsync;
        _meshServer.OnConnectionStateChanged += (state, note) => Dispatcher.BeginInvoke(() => UpdateConnectionVisuals(state, note));
        _meshServer.OnPeerLocationUpdated += loc => Dispatcher.BeginInvoke(() => UpdatePhoneLocationCard(loc));
        _meshServer.OnPeerCommandResponse += (deviceName, resp) => Dispatcher.BeginInvoke(() =>
        {
            string tag = resp.Success ? "CONFIRMED BY PHONE" : "PHONE ERROR";
            CommandDeliveryStatus.Text = tag;
            AppendTranscript(deviceName.ToUpperInvariant(), $"[{tag}] {resp.Message}");
            RemotePhoneResultText.Text = $"[{tag}] {resp.Message}";
            RefreshNotificationTimeline();
            RefreshHistory();
        });
        _meshServer.OnNotificationTimelineUpdated += _ => Dispatcher.BeginInvoke(RefreshNotificationTimeline);
        _meshServer.OnPeerConnectBriefReceived += (deviceName, summary, count) => Dispatcher.BeginInvoke(() =>
        {
            CommandDeliveryStatus.Text = $"INBOX BRIEF ({count})";
            AppendTranscript($"{deviceName.ToUpperInvariant()} INBOX", summary);
            RemotePhoneResultText.Text = summary;
            _aiEngine.SpeakAsync($"Phone connected. You have {count} recent inbox updates from Gmail and messages.");
            RefreshHistory();
        });
        _accessControl.OnLockdownTriggered += reason => Dispatcher.BeginInvoke(() =>
        {
            ApplyLockdownUi();
            AppendTranscript("SECURITY", $"[CONFIRMED] Emergency Lockdown persisted & active: {reason}");
        });

        _meshServer.Start();

        PopulateInitialScreens();
        SetupSystemTray();
        SwitchScreen("Assistant");

        _pulseTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(90) };
        _pulseTimer.Tick += (_, _) => DrawDeviceBridgeLine();
        _pulseTimer.Start();

        IsVisibleChanged += (_, _) =>
        {
            if (IsVisible && WindowState != WindowState.Minimized) _pulseTimer.Start();
            else _pulseTimer.Stop();
        };
        StateChanged += (_, _) =>
        {
            if (IsVisible && WindowState != WindowState.Minimized) _pulseTimer.Start();
            else _pulseTimer.Stop();
        };

        Closing += MainWindow_Closing;
        SourceInitialized += (_, _) => RegisterGlobalCommandBarHotkey();
        Microsoft.Win32.SystemEvents.PowerModeChanged += OnWindowsPowerModeChanged;
    }

    private void OnWindowsPowerModeChanged(object? sender, Microsoft.Win32.PowerModeChangedEventArgs e)
    {
        if (e.Mode == Microsoft.Win32.PowerModes.Resume)
        {
            _ = _meshServer.HandleWindowsPowerResumeAsync();
            Dispatcher.BeginInvoke(UpdateBridgeTiles);
        }
    }

    private void RegisterGlobalCommandBarHotkey()
    {
        try
        {
            var helper = new WindowInteropHelper(this);
            _hwndSource = HwndSource.FromHwnd(helper.Handle);
            _hwndSource?.AddHook(WndProcHotkeyHook);
            // MOD_ALT (0x0001) | MOD_CONTROL (0x0002), VK_J (0x4A)
            RegisterHotKey(helper.Handle, HotkeyId, 0x0001 | 0x0002, 0x4A);
        }
        catch { }
    }

    private IntPtr WndProcHotkeyHook(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == WmHotkey && wParam.ToInt32() == HotkeyId)
        {
            Show();
            if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
            Activate();
            SwitchScreen("Assistant");
            TxtCommandInput.Focus();
            handled = true;
        }
        return IntPtr.Zero;
    }

    private void PopulateInitialScreens()
    {
        LaptopCardTitle.Text = $"{Environment.MachineName} (Windows)";
        BridgeLaptopName.Text = Environment.MachineName;

        WelcomeHardwareText.Text =
            $"OS:             {_hardwareProfile.OsCaption} ({_hardwareProfile.Architecture})\n" +
            $"Processor:      {_hardwareProfile.ProcessorName} ({_hardwareProfile.PhysicalCores}C/{_hardwareProfile.LogicalProcessors}T)\n" +
            $"Memory:         {_hardwareProfile.TotalRamGb} GB RAM\n" +
            $"Graphics:       {_hardwareProfile.GpuName} ({_hardwareProfile.GpuVramGb} GB VRAM)\n" +
            $"System Drive:   {_hardwareProfile.SystemDriveFreeGb} GB free / {_hardwareProfile.SystemDriveTotalGb} GB total\n" +
            $"LAN Endpoint:   {_hardwareProfile.LanIpAddress ?? "Not connected"}\n" +
            $"Private VPN:    {(_hardwareProfile.VpnIpAddress is not null ? $"{_hardwareProfile.VpnIpAddress} ({_hardwareProfile.VpnProvider})" : "Not detected (Sign in to Tailscale for remote travel)")}\n" +
            $"Selected AI:    {_hardwareProfile.RecommendedAiTier} → {_hardwareProfile.RecommendedOllamaModel}";

        AiHardwareRecommendationText.Text =
            $"Detected {_hardwareProfile.TotalRamGb} GB RAM & {_hardwareProfile.GpuName}.\n" +
            $"Recommended Local LLM (Ollama): {_hardwareProfile.RecommendedOllamaModel} | STT: {_hardwareProfile.RecommendedSttEngine}";

        AllowedFoldersText.Text = string.Join("\n", _automationEngine.AllowedFolders.Select(kv => $"• {kv.Key.ToUpperInvariant(),-12} → {kv.Value}"));

        // Sync persisted UI checkboxes from actual state
        ChkCatA.IsChecked = _accessControl.IsCategoryEnabled(PermissionCategory.CategoryA_Basic);
        ChkCatB.IsChecked = _accessControl.IsCategoryEnabled(PermissionCategory.CategoryB_DeviceOperations);
        ChkCatC.IsChecked = _accessControl.IsCategoryEnabled(PermissionCategory.CategoryC_PersonalInformation);
        ChkCatD.IsChecked = _accessControl.IsCategoryEnabled(PermissionCategory.CategoryD_SensitiveActions);
        ChkAllowScreenshot.IsChecked = _accessControl.AllowScreenshotCapture;
        ChkSpeakResponses.IsChecked = _accessControl.SpeakResponsesPreference;
        ChkPauseLocation.IsChecked = _locationService.IsLocationSharingPaused;
        ChkAutoStart.IsChecked = IsAutoStartRegistered();

        ApplyLockdownUi();
        AppendTranscript("JARVIS", $"Online on {Environment.MachineName}. Local-first AI ({_hardwareProfile.RecommendedOllamaModel}) ready.");
        if (_accessControl.IsLockdownActive)
        {
            AppendTranscript("SECURITY", "Persisted Emergency Lockdown is active. Remote access remains blocked until Windows owner verification.");
        }

        GenerateAndDisplayPairingOffer();
        RefreshPairedDevices();
        RefreshHistory();
        UpdateBridgeTiles();
    }

    private void ApplyLockdownUi()
    {
        bool locked = _accessControl.IsLockdownActive;
        LockdownBanner.Visibility = locked ? Visibility.Visible : Visibility.Collapsed;
        BtnPauseRemote.Content = _accessControl.IsRemoteAccessPaused ? "Resume Remote" : "Pause Remote";
        UpdateBridgeTiles();
    }

    private void UpdateBridgeTiles()
    {
        var peer = _database.GetAllPairedDevices().FirstOrDefault(d => !d.IsRevoked && d.Platform == "Android");
        var (hasBat, batPct, isChg) = HardwareDetector.GetBatteryStatus();
        string lapBat = hasBat && batPct.HasValue ? $"{batPct}%{(isChg == true ? " CHG" : "")}" : "AC";
        string lanText = _hardwareProfile.LanIpAddress ?? "Offline";
        string vpnText = _hardwareProfile.VpnIpAddress is not null ? $" • VPN {_hardwareProfile.VpnIpAddress}" : "";
        BridgeLaptopMeta.Text = $"LAN {lanText}{vpnText} • Bat {lapBat}";

        if (_accessControl.IsLockdownActive)
        {
            BridgeLaptopBadgeText.Text = "LOCKDOWN";
            BridgeLaptopBadgeText.Foreground = (System.Windows.Media.Brush)FindResource("DangerRedBrush");
            BridgeLinkLabel.Text = "LOCKDOWN ACTIVE";
            BridgeLinkLabel.Foreground = (System.Windows.Media.Brush)FindResource("DangerRedBrush");
            SidebarConnStatusText.Text = "LOCKDOWN • REMOTE BLOCKED";
            SidebarConnStatusText.Foreground = (System.Windows.Media.Brush)FindResource("DangerRedBrush");
        }
        else
        {
            BridgeLaptopBadgeText.Text = "ONLINE";
            BridgeLaptopBadgeText.Foreground = (System.Windows.Media.Brush)FindResource("AccentTealBrush");
        }

        if (peer is null)
        {
            BridgePhoneName.Text = "No Phone Paired";
            BridgePhoneBadgeText.Text = "UNPAIRED";
            BridgePhoneBadgeText.Foreground = (System.Windows.Media.Brush)FindResource("TextSecondaryBrush");
            BridgePhoneMeta.Text = "Open Device Pairing (QR) to link your Android phone.";
            if (!_accessControl.IsLockdownActive)
            {
                BridgeLinkLabel.Text = "UNPAIRED";
                BridgeLinkLabel.Foreground = (System.Windows.Media.Brush)FindResource("TextSecondaryBrush");
                SidebarConnStatusText.Text = "UNPAIRED";
            }
        }
        else
        {
            BridgePhoneName.Text = peer.DeviceName;
            string phoneBat = _lastPhoneLocation?.BatteryPercent is int pb ? $"{pb}%" : "--";
            string lastSeen = peer.LastSeenUtc?.ToLocalTime().ToString("HH:mm:ss") ?? "Never";
            BridgePhoneMeta.Text = $"ID {peer.DeviceId} • Bat {phoneBat} • Seen {lastSeen}";

            if (!_accessControl.IsLockdownActive)
            {
                var st = _meshServer.CurrentPeerState;
                bool active = st is ConnectionState.ConnectedLocally or ConnectionState.ConnectedRemotely;
                BridgePhoneBadgeText.Text = st switch
                {
                    ConnectionState.ConnectedLocally => "LAN ACTIVE",
                    ConnectionState.ConnectedRemotely => "TAILSCALE",
                    ConnectionState.Connecting or ConnectionState.Reconnecting => "CONNECTING",
                    _ => "OFFLINE"
                };
                BridgePhoneBadgeText.Foreground = active
                    ? (System.Windows.Media.Brush)FindResource("AccentTealBrush")
                    : (System.Windows.Media.Brush)FindResource("WarningAmberBrush");
                BridgeLinkLabel.Text = BridgePhoneBadgeText.Text;
                BridgeLinkLabel.Foreground = BridgePhoneBadgeText.Foreground;
                SidebarConnStatusText.Text = $"{BridgePhoneBadgeText.Text} • {peer.DeviceName}";
                SidebarConnStatusText.Foreground = BridgePhoneBadgeText.Foreground;
            }
            RemotePhoneHeaderName.Text = peer.DeviceName;
            RemotePhoneStatusBadge.Text = BridgePhoneBadgeText.Text;
            RemotePhoneStatusBadge.Foreground = BridgePhoneBadgeText.Foreground;
            RemotePhoneLastSeenText.Text = $"ID {peer.DeviceId} • Battery {phoneBat} • Last seen: {lastSeen}";
            RemotePhoneRecoveryHint.Visibility = (_meshServer.CurrentPeerState is ConnectionState.ConnectedLocally or ConnectionState.ConnectedRemotely)
                ? Visibility.Collapsed
                : Visibility.Visible;
        }
        DrawDeviceBridgeLine();
    }

    private void DrawDeviceBridgeLine()
    {
        BridgeCanvas.Children.Clear();
        double w = BridgeCanvas.Width;
        double y = BridgeCanvas.Height / 2;

        bool locked = _accessControl.IsLockdownActive;
        var st = _meshServer.CurrentPeerState;
        bool active = !locked && st is ConnectionState.ConnectedLocally or ConnectionState.ConnectedRemotely;

        var strokeBrush = locked
            ? (System.Windows.Media.Brush)FindResource("DangerRedBrush")
            : active
                ? (System.Windows.Media.Brush)FindResource("AccentTealBrush")
                : (System.Windows.Media.Brush)FindResource("BorderBrush");

        var line = new Line
        {
            X1 = 10, Y1 = y, X2 = w - 10, Y2 = y,
            Stroke = strokeBrush,
            StrokeThickness = active ? 2 : 1.5,
            StrokeDashArray = active ? null : new DoubleCollection { 4, 4 }
        };
        BridgeCanvas.Children.Add(line);

        // End nodes
        foreach (double x in new[] { 6.0, w - 14.0 })
        {
            var dot = new Ellipse { Width = 8, Height = 8, Fill = strokeBrush };
            Canvas.SetLeft(dot, x);
            Canvas.SetTop(dot, y - 4);
            BridgeCanvas.Children.Add(dot);
        }

        // Subtle pulse only when active AND Windows animations are enabled (reduced motion respected)
        if (active && SystemParameters.ClientAreaAnimation)
        {
            _pulsePos = (_pulsePos + 0.05) % 1.0;
            double px = 14 + _pulsePos * (w - 36);
            var pulse = new Ellipse
            {
                Width = 8, Height = 8,
                Fill = (System.Windows.Media.Brush)FindResource("AccentTealBrush"),
                Opacity = 0.85
            };
            Canvas.SetLeft(pulse, px);
            Canvas.SetTop(pulse, y - 4);
            BridgeCanvas.Children.Add(pulse);
        }
    }

    private void SetupSystemTray()
    {
        _trayIcon = new Forms.NotifyIcon
        {
            Icon = System.Drawing.SystemIcons.Shield,
            Visible = true,
            Text = "J.A.R.V.I.S. Private Device Console"
        };
        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Open JARVIS Console", null, (_, _) => Dispatcher.Invoke(() => { Show(); WindowState = WindowState.Normal; Activate(); }));
        menu.Items.Add("Pause / Resume Remote Access", null, (_, _) => Dispatcher.Invoke(() => BtnPauseRemote_Click(this, new RoutedEventArgs())));
        menu.Items.Add("Emergency Lockdown", null, (_, _) => Dispatcher.Invoke(() => BtnLockdown_Click(this, new RoutedEventArgs())));
        menu.Items.Add(new Forms.ToolStripSeparator());
        menu.Items.Add("Quit JARVIS", null, (_, _) => Dispatcher.Invoke(ShutdownCompletely));
        _trayIcon.ContextMenuStrip = menu;
        _trayIcon.DoubleClick += (_, _) => Dispatcher.Invoke(() => { Show(); WindowState = WindowState.Normal; Activate(); });
    }

    private void MainWindow_Closing(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        e.Cancel = true;
        Hide();
        if (!_trayHintShown && _trayIcon is not null)
        {
            _trayHintShown = true;
            _trayIcon.ShowBalloonTip(
                3000,
                "J.A.R.V.I.S. is still running",
                "JARVIS moved to the System Tray so your phone stays connected. Double-click the shield icon or Desktop shortcut to reopen.",
                Forms.ToolTipIcon.Info);
        }
    }

    private async void BtnAskPhoto_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new Microsoft.Win32.OpenFileDialog
        {
            Title = "Select a photo for JARVIS Local Vision Q&A",
            Filter = "Images (*.jpg;*.jpeg;*.png;*.webp;*.bmp)|*.jpg;*.jpeg;*.png;*.webp;*.bmp"
        };
        if (dlg.ShowDialog() != true) return;

        string question = TxtCommandInput.Text.Trim();
        if (string.IsNullOrWhiteSpace(question))
            question = "Explain clearly what is in this photo.";
        TxtCommandInput.Clear();

        string fileName = System.IO.Path.GetFileName(dlg.FileName);
        AppendTranscript("YOU (PHOTO)", $"[{fileName}] {question}");
        CommandDeliveryStatus.Text = "ANALYZING PHOTO LOCALLY...";

        try
        {
            byte[] imgBytes = await File.ReadAllBytesAsync(dlg.FileName);
            if (imgBytes.Length > 10 * 1024 * 1024)
            {
                AppendTranscript("JARVIS", "Image is larger than 10 MB. Please choose a smaller image.");
                CommandDeliveryStatus.Text = "TOO LARGE";
                return;
            }
            string b64 = Convert.ToBase64String(imgBytes);
            string answer = await _aiEngine.AnalyzeImageAsync(question, b64);
            AppendTranscript("JARVIS (VISION)", answer);
            CommandDeliveryStatus.Text = "VISION COMPLETE";
            _aiEngine.SpeakAsync(answer);
        }
        catch (Exception ex)
        {
            AppendTranscript("JARVIS", $"Could not analyze photo: {ex.Message}");
            CommandDeliveryStatus.Text = "ERROR";
        }
    }

    private void ShutdownCompletely()
    {
        try { Microsoft.Win32.SystemEvents.PowerModeChanged -= OnWindowsPowerModeChanged; } catch { }
        try
        {
            var helper = new WindowInteropHelper(this);
            UnregisterHotKey(helper.Handle, HotkeyId);
            _hwndSource?.RemoveHook(WndProcHotkeyHook);
        }
        catch { }
        _pulseTimer.Stop();
        _meshServer.Dispose();
        if (_trayIcon is not null)
        {
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
        }
        System.Windows.Application.Current.Shutdown();
    }

    private void Nav_Click(object sender, RoutedEventArgs e)
    {
        if (sender is System.Windows.Controls.Button btn && btn.CommandParameter is string screenKey)
        {
            SwitchScreen(screenKey);
        }
    }

    private void SwitchScreen(string key)
    {
        UIElement[] screens =
        [
            ScreenWelcome, ScreenPairing, ScreenAssistant, ScreenConnections, ScreenLocation,
            ScreenRemoteControl, ScreenAutomations, ScreenFiles, ScreenAiModels, ScreenSecurity, ScreenPrivacy, ScreenHistory
        ];
        foreach (var s in screens) s.Visibility = Visibility.Collapsed;

        // Clear active visual state on sidebar buttons
        System.Windows.Controls.Button[] navButtons =
        [
            NavAssistant, NavWelcome, NavPairing, NavConnections, NavLocation,
            NavRemoteControl, NavAutomations, NavFiles, NavAiModels, NavSecurity, NavPrivacy, NavHistory
        ];
        foreach (var b in navButtons) b.Tag = null;

        switch (key)
        {
            case "Welcome": ScreenWelcome.Visibility = Visibility.Visible; NavWelcome.Tag = "ACTIVE"; TopScreenTitle.Text = "Hardware Readiness"; break;
            case "Pairing": ScreenPairing.Visibility = Visibility.Visible; NavPairing.Tag = "ACTIVE"; TopScreenTitle.Text = "Device Pairing (QR)"; break;
            case "Assistant": ScreenAssistant.Visibility = Visibility.Visible; NavAssistant.Tag = "ACTIVE"; TopScreenTitle.Text = "Dashboard & Assistant"; UpdateBridgeTiles(); break;
            case "Connections": ScreenConnections.Visibility = Visibility.Visible; NavConnections.Tag = "ACTIVE"; TopScreenTitle.Text = "Connection Manager"; RefreshPairedDevices(); break;
            case "Location": ScreenLocation.Visibility = Visibility.Visible; NavLocation.Tag = "ACTIVE"; TopScreenTitle.Text = "Find My & Location"; break;
            case "RemoteControl": ScreenRemoteControl.Visibility = Visibility.Visible; NavRemoteControl.Tag = "ACTIVE"; TopScreenTitle.Text = "Remote Phone Control"; break;
            case "Automations": ScreenAutomations.Visibility = Visibility.Visible; NavAutomations.Tag = "ACTIVE"; TopScreenTitle.Text = "Automations & Tools"; RefreshAutomationsView(); break;
            case "Files": ScreenFiles.Visibility = Visibility.Visible; NavFiles.Tag = "ACTIVE"; TopScreenTitle.Text = "Secure File Sharing"; break;
            case "AiModels": ScreenAiModels.Visibility = Visibility.Visible; NavAiModels.Tag = "ACTIVE"; TopScreenTitle.Text = "Local AI Models"; break;
            case "Security": ScreenSecurity.Visibility = Visibility.Visible; NavSecurity.Tag = "ACTIVE"; TopScreenTitle.Text = "Security Centre"; break;
            case "Privacy": ScreenPrivacy.Visibility = Visibility.Visible; NavPrivacy.Tag = "ACTIVE"; TopScreenTitle.Text = "Privacy & Data"; break;
            case "History": ScreenHistory.Visibility = Visibility.Visible; NavHistory.Tag = "ACTIVE"; TopScreenTitle.Text = "Activity History"; RefreshHistory(); break;
        }
    }

    private void RefreshAutomationsView()
    {
        ChkQuietHours.IsChecked = _automationHub.GetQuietHoursConfig().Enabled;
        IntegrationsList.Items.Clear();
        foreach (var item in _automationHub.GetIntegrations())
        {
            string sync = item.LastSyncUtc.HasValue ? item.LastSyncUtc.Value.ToLocalTime().ToString("HH:mm") : "Never";
            IntegrationsList.Items.Add($"{item.Provider,-14} | {(item.IsOptedIn ? "OPTED IN " : "OFF      ")} | Sync: {sync,-5} | {item.CachedSummary}");
        }
    }

    private void BtnPreviewNlRoutine_Click(object sender, RoutedEventArgs e)
    {
        string prompt = TxtNlRoutineInput.Text.Trim();
        if (string.IsNullOrEmpty(prompt)) return;
        var preview = _automationHub.ParseNaturalLanguageRoutinePreview(prompt);
        _automationHub.SaveRoutine(preview);
        var stepLines = preview.Steps.Select((s, i) => $"  {i + 1}. {s.Label} ({s.Action}){(s.IsSensitive ? " [Requires Approval]" : "")}");
        RoutineOutputText.Text = $"Preview saved as '{preview.Name}' [Trigger: {preview.Trigger}]:\n" + string.Join("\n", stepLines);
    }

    private void BtnSearchDocs_Click(object sender, RoutedEventArgs e)
    {
        DocSearchResultsList.Items.Clear();
        string q = TxtDocSearchQuery.Text.Trim();
        if (string.IsNullOrEmpty(q)) return;
        var hits = _automationHub.SearchDocumentsWithCitations(_automationEngine.AllowedFolders, q);
        if (hits.Count == 0)
        {
            DocSearchResultsList.Items.Add($"No matches for '{q}' in allowlisted folders/PDFs/notes.");
            return;
        }
        foreach (var h in hits)
        {
            DocSearchResultsList.Items.Add($"[{h.FolderAlias}/{h.FileName}:L{h.LineNumber}] {h.Snippet}");
        }
    }

    private async void Presentation_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not System.Windows.Controls.Button btn || btn.Tag is not string op) return;
        var res = await _automationEngine.ExecuteAsync(
            new CommandRequest(Guid.NewGuid().ToString("N"), "presentation.control", new() { ["operation"] = op }),
            "WindowsLocal", isRemoteRequest: false);
        ToolsFeedbackText.Text = res.Message;
    }

    private void ChkQuietHours_Click(object sender, RoutedEventArgs e)
    {
        bool enabled = ChkQuietHours.IsChecked == true;
        _automationHub.ConfigureQuietHours(enabled, 22, 7);
        ToolsFeedbackText.Text = enabled
            ? "Quiet Hours enabled (22:00–07:00): non-critical alerts will buffer into a digest."
            : "Quiet Hours disabled: alerts deliver immediately.";
    }

    private void BtnExportBackup_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            string backupJson = _automationHub.ExportEncryptedBackup("JARVIS-LOCAL-OWNER-KEY-2026");
            string outPath = System.IO.Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments),
                $"JARVIS-Backup-{DateTime.Now:yyyyMMdd-HHmm}.jarvisbak");
            File.WriteAllText(outPath, backupJson);
            ToolsFeedbackText.Text = $"Encrypted AES-256-GCM backup saved to: {outPath}";
        }
        catch (Exception ex)
        {
            ToolsFeedbackText.Text = $"Backup failed: {ex.Message}";
        }
    }

    private void BtnToggleIntegration_Click(object sender, RoutedEventArgs e)
    {
        int idx = IntegrationsList.SelectedIndex;
        var all = _automationHub.GetIntegrations();
        if (idx < 0 || idx >= all.Count) return;
        var current = all[idx];
        _automationHub.SetIntegrationOptIn(current.Provider, !current.IsOptedIn);
        RefreshAutomationsView();
    }

    private void GoToPairing_Click(object sender, RoutedEventArgs e) => SwitchScreen("Pairing");
    private void GoToHistory_Click(object sender, RoutedEventArgs e) => SwitchScreen("History");

    private void GenerateAndDisplayPairingOffer()
    {
        var offer = _meshServer.GenerateNewPairingOffer();
        PairingCodeText.Text = offer.OneTimeCode;
        PairingEndpointsText.Text =
            $"Device ID: {offer.DeviceId}\n" +
            $"LAN:       {(offer.LanEndpoint is not null ? $"{offer.LanEndpoint}:{offer.Port}" : "Not connected")}\n" +
            $"Tailscale: {(offer.VpnEndpoint is not null ? $"{offer.VpnEndpoint}:{offer.Port}" : "Not connected")}";

        byte[] pngBytes = DeviceIdentityManager.RenderPairingQrPng(offer);
        using var ms = new MemoryStream(pngBytes);
        var bmp = new BitmapImage();
        bmp.BeginInit();
        bmp.CacheOption = BitmapCacheOption.OnLoad;
        bmp.StreamSource = ms;
        bmp.EndInit();
        PairingQrImage.Source = bmp;
    }

    private void BtnGeneratePairing_Click(object sender, RoutedEventArgs e) => GenerateAndDisplayPairingOffer();

    private Task<bool> HandlePairingApprovalAsync(PairedDeviceRecord candidate)
    {
        var tcs = new TaskCompletionSource<bool>();
        Dispatcher.Invoke(() =>
        {
            var res = System.Windows.MessageBox.Show(
                $"Approve permanent encrypted pairing?\n\nDevice: {candidate.DeviceName} ({candidate.Platform})\nID: {candidate.DeviceId}\nIP: {candidate.LastKnownLanEndpoint}",
                "J.A.R.V.I.S. Mutual Pairing",
                MessageBoxButton.YesNo,
                MessageBoxImage.Question);
            tcs.SetResult(res == MessageBoxResult.Yes);
            if (res == MessageBoxResult.Yes)
            {
                RefreshPairedDevices();
                UpdateBridgeTiles();
            }
        });
        return tcs.Task;
    }

    private void UpdateConnectionVisuals(ConnectionState state, string note)
    {
        SidebarMeshInfoText.Text = note;
        UpdateBridgeTiles();
    }

    private async void TxtCommandInput_KeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == Key.Enter) await ExecuteCommandInputAsync();
    }

    private async void BtnExecuteCommand_Click(object sender, RoutedEventArgs e) => await ExecuteCommandInputAsync();

    private async void QuickCmd_Click(object sender, RoutedEventArgs e)
    {
        if (sender is System.Windows.Controls.Button btn && btn.Tag is string cmd)
        {
            TxtCommandInput.Text = cmd;
            await ExecuteCommandInputAsync();
        }
    }

    private async Task ExecuteCommandInputAsync()
    {
        string input = TxtCommandInput.Text.Trim();
        if (string.IsNullOrWhiteSpace(input)) return;
        TxtCommandInput.Clear();

        AppendTranscript("YOU", input);
        CommandDeliveryStatus.Text = "ROUTING...";
        var intent = _aiEngine.RouteCommand(input);

        if (intent.Action == "ai.chat")
        {
            CommandDeliveryStatus.Text = "LOCAL AI...";
            string reply = await _aiEngine.GenerateLocalResponseAsync(intent.OriginalText);
            CommandDeliveryStatus.Text = "LOCAL REPLY";
            AppendTranscript("JARVIS", reply);
            _aiEngine.SpeakAsync(reply);
            return;
        }

        if (intent.Target == TargetDevice.Android)
        {
            var peer = _database.GetAllPairedDevices().FirstOrDefault(d => !d.IsRevoked && d.Platform == "Android");
            if (peer is null)
            {
                CommandDeliveryStatus.Text = "UNPAIRED";
                AppendTranscript("JARVIS", "No paired Android phone found. Open Device Pairing (QR) first.");
                return;
            }

            bool sent = await _meshServer.SendCommandToPeerAsync(peer.DeviceId, new CommandRequest(Guid.NewGuid().ToString("N"), intent.Action, intent.Parameters));
            CommandDeliveryStatus.Text = sent ? "SENT TO PHONE" : "PHONE OFFLINE";
            if (intent.Action == "location.get")
            {
                SwitchScreen("Location");
                var phoneLoc = _meshServer.GetAllLatestPeerLocations().FirstOrDefault();
                string msg = sent
                    ? "[SENT] Requested live GPS refresh from paired phone." + (phoneLoc is not null ? $" Last cached: {phoneLoc.Latitude:F5}, {phoneLoc.Longitude:F5}" : "")
                    : phoneLoc is not null
                        ? $"[OFFLINE] Showing stale cached phone location ({phoneLoc.TimestampUtc.ToLocalTime():g}): {phoneLoc.Latitude:F5}, {phoneLoc.Longitude:F5}"
                        : "[OFFLINE] Phone is disconnected and has no cached location yet.";
                AppendTranscript("JARVIS", msg);
                _aiEngine.SpeakAsync(msg);
                return;
            }

            string reply = sent
                ? $"[SENT] Encrypted command '{intent.Action}' dispatched to {peer.DeviceName} (awaiting device execution)."
                : $"[OFFLINE] {peer.DeviceName} is disconnected. Ensure phone is online over Home Wi-Fi or Tailscale.";
            AppendTranscript("JARVIS", reply);
            _aiEngine.SpeakAsync(reply);
            return;
        }

        var req = new CommandRequest(Guid.NewGuid().ToString("N"), intent.Action, intent.Parameters);
        var res = await _automationEngine.ExecuteAsync(
            req,
            sourceDevice: Environment.MachineName,
            isRemoteRequest: false,
            localSummarizer: txt => _aiEngine.GenerateLocalResponseAsync($"Summarize:\n{txt}"));

        if (res.RequiresConfirmation && !string.IsNullOrWhiteSpace(res.ConfirmationToken))
        {
            CommandDeliveryStatus.Text = "CONFIRMATION REQUIRED";
            var confirm = System.Windows.MessageBox.Show(
                $"Sensitive Action (Category D):\n\nAction: {intent.Action}\nConfirm execution?",
                "J.A.R.V.I.S. Confirmation Required",
                MessageBoxButton.YesNo,
                MessageBoxImage.Warning);

            if (confirm == MessageBoxResult.Yes)
            {
                var confirmedReq = req with { UserConfirmed = true, ConfirmationToken = res.ConfirmationToken };
                res = await _automationEngine.ExecuteAsync(confirmedReq, Environment.MachineName, false);
            }
            else
            {
                CommandDeliveryStatus.Text = "CANCELLED";
                AppendTranscript("JARVIS", $"[CANCELLED] Sensitive action '{intent.Action}' was not executed.");
                return;
            }
        }

        CommandDeliveryStatus.Text = res.Success ? "CONFIRMED" : "FAILED";
        AppendTranscript("JARVIS", $"[{(res.Success ? "CONFIRMED" : "FAILED")}] {res.Message}");
        _aiEngine.SpeakAsync(res.Message);
        RefreshHistory();
    }

    private void AppendTranscript(string speaker, string message)
    {
        AssistantTranscriptText.Text += $"[{DateTime.Now:HH:mm:ss}] {speaker}: {message}\n\n";
        ChatScroll.ScrollToEnd();
    }

    private void RefreshPairedDevices()
    {
        var (lan, vpn, vpnProv) = HardwareDetector.DetectNetworkEndpoints();
        ConnEndpointsSummary.Text =
            $"Device ID: {_identityManager.LocalIdentity.DeviceId} • Port 8443\n" +
            $"LAN: {lan ?? "Disconnected"} | Tailscale/VPN: {(vpn is not null ? $"{vpn} ({vpnProv})" : "Not Connected")}";

        PairedDevicesList.Items.Clear();
        foreach (var d in _database.GetAllPairedDevices())
        {
            string status = d.IsRevoked ? "REVOKED" : "AUTHORIZED";
            PairedDevicesList.Items.Add($"{d.DeviceId} | {d.DeviceName} ({d.Platform}) | {status} | Last seen: {d.LastSeenUtc?.ToLocalTime():g}");
        }
        UpdateBridgeTiles();
    }

    private void BtnRefreshDevices_Click(object sender, RoutedEventArgs e) => RefreshPairedDevices();

    private void BtnRevokeDevice_Click(object sender, RoutedEventArgs e)
    {
        if (PairedDevicesList.SelectedItem is not string line) return;
        string deviceId = line.Split('|')[0].Trim();
        _database.RevokePairedDevice(deviceId);
        _accessControl.RevokeSessionsForDevice(deviceId);
        _database.LogActivity(Environment.MachineName, "security.revoke_device", PermissionCategory.CategoryD_SensitiveActions, true, $"Revoked {deviceId}");
        RefreshPairedDevices();
    }

    private async void BtnLocateLaptop_Click(object sender, RoutedEventArgs e)
    {
        LaptopFindMyDetails.Text = "Querying Windows Location API...";
        _lastLaptopLocation = await _locationService.GetCurrentLocationAsync();
        bool isStale = (DateTimeOffset.UtcNow - _lastLaptopLocation.TimestampUtc) > TimeSpan.FromMinutes(5);
        LaptopFindMyDetails.Text =
            $"Status:   {_lastLaptopLocation.Status}{(isStale ? " [STALE DATA]" : "")}\n" +
            $"Coords:   {(_lastLaptopLocation.Latitude.HasValue ? $"{_lastLaptopLocation.Latitude:F6}, {_lastLaptopLocation.Longitude:F6}" : "Unavailable")}\n" +
            $"Accuracy: {(_lastLaptopLocation.AccuracyMeters.HasValue ? $"±{_lastLaptopLocation.AccuracyMeters} m" : "N/A")}\n" +
            $"Provider: {_lastLaptopLocation.Provider}\n" +
            $"Updated:  {_lastLaptopLocation.TimestampUtc.ToLocalTime():g}\n" +
            $"Note:     {_lastLaptopLocation.Note}";
    }

    private void UpdatePhoneLocationCard(DeviceLocationReport loc)
    {
        _lastPhoneLocation = loc;
        bool isStale = (DateTimeOffset.UtcNow - loc.TimestampUtc) > TimeSpan.FromMinutes(5);
        PhoneFindMyDetails.Text =
            $"Status:   {loc.Status}{(isStale ? " [STALE DATA]" : "")}\n" +
            $"Coords:   {(loc.Latitude.HasValue ? $"{loc.Latitude:F6}, {loc.Longitude:F6}" : "Unavailable")}\n" +
            $"Accuracy: {(loc.AccuracyMeters.HasValue ? $"±{loc.AccuracyMeters} m" : "N/A")}\n" +
            $"Battery:  {(loc.BatteryPercent.HasValue ? $"{loc.BatteryPercent}%" : "Unknown")}\n" +
            $"Updated:  {loc.TimestampUtc.ToLocalTime():g}";
        UpdateBridgeTiles();
    }

    private void ChkLostDeviceMode_Click(object sender, RoutedEventArgs e)
    {
        _lostDeviceMode = ChkLostDeviceMode.IsChecked == true;
        if (_lostDeviceMode)
        {
            _accessControl.RevokeAllSessions();
            _database.LogActivity(Environment.MachineName, "security.lost_device_mode", PermissionCategory.CategoryD_SensitiveActions, true, "Lost Device Mode enabled: revoked all active remote sessions.");
            LostModeExplanationText.Text = "LOST DEVICE MODE ACTIVE: All active remote sessions have been revoked. Last known location & timestamp remain visible; you can still open the map, lock Windows, or delete history.";
            RefreshHistory();
        }
        else
        {
            LostModeExplanationText.Text = "Lost Device Mode off. Paired devices may establish new authenticated sessions.";
        }
        UpdateBridgeTiles();
    }

    private async void BtnLocatePhone_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("location.get", new());
    private async void BtnRingPhone_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("device.ring", new());
    private async void BtnLockPhone_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("device.lock", new());
    private async void BtnPhoneBattery_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("system.battery", new());
    private async void BtnPhoneInboxBrief_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("notify.summaries", new());

    private async void BtnSendPhoneNotification_Click(object sender, RoutedEventArgs e)
    {
        string msg = TxtPhoneNotifyMessage.Text.Trim();
        if (string.IsNullOrWhiteSpace(msg)) return;
        await SendPhoneNotificationWithQueueAsync("J.A.R.V.I.S. Windows", msg, "Alert");
        TxtPhoneNotifyMessage.Clear();
    }

    private async void BtnSendReplyDraft_Click(object sender, RoutedEventArgs e)
    {
        if (_accessControl.IsLockdownActive)
        {
            RemotePhoneResultText.Text = "[BLOCKED] Emergency Lockdown is active. Restore access first.";
            return;
        }
        var peer = _database.GetAllPairedDevices().FirstOrDefault(d => !d.IsRevoked && d.Platform == "Android");
        if (peer is null)
        {
            RemotePhoneResultText.Text = "[UNPAIRED] No paired phone found.";
            return;
        }
        string recipient = TxtReplyRecipient.Text.Trim();
        string phone = TxtReplyPhone.Text.Trim();
        string body = TxtReplyDraftBody.Text.Trim();
        string app = (CmbReplyApp.SelectedItem as ComboBoxItem)?.Content?.ToString() ?? "WhatsApp";
        if (string.IsNullOrWhiteSpace(recipient) && string.IsNullOrWhiteSpace(phone))
        {
            RemotePhoneResultText.Text = "Enter a recipient name/alias or phone number.";
            return;
        }
        if (string.IsNullOrWhiteSpace(body))
        {
            RemotePhoneResultText.Text = "Enter a draft message to hand off to your phone.";
            return;
        }

        var item = await _meshServer.QueueOrSendDraftToPhoneAsync(
            peer.DeviceId,
            string.IsNullOrWhiteSpace(recipient) ? phone : recipient,
            phone,
            app,
            "Personal",
            body,
            expiryMinutes: 30);
        RemotePhoneResultText.Text = $"[{item.Status.ToUpperInvariant()}] {item.StatusDetail}";
        TxtReplyDraftBody.Clear();
        RefreshNotificationTimeline();
    }

    private async void BtnSendTestAlert_Click(object sender, RoutedEventArgs e)
    {
        string stamp = DateTime.Now.ToString("HH:mm:ss");
        await SendPhoneNotificationWithQueueAsync(
            "J.A.R.V.I.S. Test Alert",
            $"Test alert from {Environment.MachineName} at {stamp}. Verify this appears on OnePlus and NoiseFit Endeavour Pro.",
            "Test");
    }

    private async Task SendPhoneNotificationWithQueueAsync(string title, string message, string category)
    {
        if (_accessControl.IsLockdownActive)
        {
            RemotePhoneResultText.Text = "[BLOCKED] Emergency Lockdown is active. Restore access first.";
            return;
        }
        var peer = _database.GetAllPairedDevices().FirstOrDefault(d => !d.IsRevoked && d.Platform == "Android");
        if (peer is null)
        {
            RemotePhoneResultText.Text = "[UNPAIRED] No paired phone found. Pair your phone first in Device Pairing.";
            return;
        }

        var item = await _meshServer.QueueOrSendNotificationAsync(peer.DeviceId, title, message, category, expiryMinutes: 15);
        RemotePhoneResultText.Text = $"[{item.Status.ToUpperInvariant()}] {item.StatusDetail}";
        RefreshNotificationTimeline();
    }

    private void BtnCancelPendingAlert_Click(object sender, RoutedEventArgs e)
    {
        if (AlertTimelineList.SelectedItem is not string line) return;
        int idx = line.IndexOf("[id:", StringComparison.Ordinal);
        if (idx < 0) return;
        string idPart = line[(idx + 4)..].TrimEnd(']');
        if (_meshServer.CancelQueuedNotification(idPart))
        {
            RemotePhoneResultText.Text = $"[CANCELLED] Pending alert '{idPart}' cancelled before delivery.";
            RefreshNotificationTimeline();
        }
    }

    private void RefreshNotificationTimeline()
    {
        AlertTimelineList.Items.Clear();
        foreach (var item in _meshServer.GetNotificationTimeline())
        {
            AlertTimelineList.Items.Add(
                $"[{item.CreatedUtc.ToLocalTime():HH:mm:ss}] [{item.Status}] {item.Title}: {item.Message} — {item.StatusDetail} [id:{item.AlertId}]");
        }
    }

    private async void Routine_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not System.Windows.Controls.Button btn || btn.Tag is not string routineId) return;
        switch (routineId)
        {
            case "start_coding":
                AppendTranscript("ROUTINE", "▶ Running 'Start Coding' (ChatGPT + Antigravity + VS Code + WhatsApp)...");
                TxtCommandInput.Text = "open chatgpt"; await ExecuteCommandInputAsync();
                TxtCommandInput.Text = "open antigravity"; await ExecuteCommandInputAsync();
                TxtCommandInput.Text = "open vscode"; await ExecuteCommandInputAsync();
                TxtCommandInput.Text = "open whatsapp"; await ExecuteCommandInputAsync();
                break;
            case "morning_brief":
                AppendTranscript("ROUTINE", "☀ Running 'Morning Brief' (Laptop Battery + Storage + Phone Battery)...");
                TxtCommandInput.Text = "Jarvis, laptop ki battery kitni hai?"; await ExecuteCommandInputAsync();
                TxtCommandInput.Text = "Jarvis, laptop storage status batao"; await ExecuteCommandInputAsync();
                await SendPhoneCommandAsync("system.battery", new());
                break;
            case "wrap_up":
                AppendTranscript("ROUTINE", "☾ Running 'Wrap Up' (Status check + Notification to phone)...");
                TxtCommandInput.Text = "Jarvis, laptop ki battery kitni hai?"; await ExecuteCommandInputAsync();
                await SendPhoneNotificationWithQueueAsync("J.A.R.V.I.S. Wrap Up", $"Work session wrapped up on {Environment.MachineName}.", "Routine");
                break;
        }
    }

    private async Task SendPhoneCommandAsync(string action, Dictionary<string, string> parameters)
    {
        if (_accessControl.IsLockdownActive)
        {
            RemotePhoneResultText.Text = "[BLOCKED] Emergency Lockdown is active. Restore access first.";
            return;
        }
        var peer = _database.GetAllPairedDevices().FirstOrDefault(d => !d.IsRevoked && d.Platform == "Android");
        if (peer is null)
        {
            RemotePhoneResultText.Text = "[UNPAIRED] No paired phone found. Pair your phone first in Device Pairing.";
            return;
        }

        bool sent = await _meshServer.SendCommandToPeerAsync(peer.DeviceId, new CommandRequest(Guid.NewGuid().ToString("N"), action, parameters));
        RemotePhoneResultText.Text = sent
            ? $"[SENT] Encrypted command '{action}' dispatched to {peer.DeviceName}."
            : $"[OFFLINE] {peer.DeviceName} is not currently connected to the live WebSocket tunnel.";
    }

    private void BtnMapLaptop_Click(object sender, RoutedEventArgs e) => OpenOsmMap(_lastLaptopLocation);
    private void BtnMapPhone_Click(object sender, RoutedEventArgs e) => OpenOsmMap(_lastPhoneLocation);

    private static void OpenOsmMap(DeviceLocationReport? loc)
    {
        if (loc is null || !loc.Latitude.HasValue || !loc.Longitude.HasValue)
        {
            System.Windows.MessageBox.Show("No verified coordinates available yet. Click 'Locate Now' first.", "J.A.R.V.I.S. Location", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        string url = $"https://www.openstreetmap.org/?mlat={loc.Latitude.Value:F6}&mlon={loc.Longitude.Value:F6}#map=16/{loc.Latitude.Value:F6}/{loc.Longitude.Value:F6}";
        Process.Start(new ProcessStartInfo { FileName = url, UseShellExecute = true });
    }

    private async void BtnRingLaptop_Click(object sender, RoutedEventArgs e) =>
        await _automationEngine.ExecuteAsync(new CommandRequest(Guid.NewGuid().ToString("N"), "device.ring", new()), Environment.MachineName, false);

    private async void BtnLockLaptop_Click(object sender, RoutedEventArgs e) =>
        await _automationEngine.ExecuteAsync(new CommandRequest(Guid.NewGuid().ToString("N"), "device.lock", new()), Environment.MachineName, false);

    private void ChkPauseLocation_Changed(object sender, RoutedEventArgs e)
    {
        if (_locationService is not null)
            _locationService.IsLocationSharingPaused = ChkPauseLocation.IsChecked == true;
    }

    private async void BtnHashFile_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new Microsoft.Win32.OpenFileDialog();
        if (dlg.ShowDialog() == true)
        {
            string sha = await CryptoEngine.ComputeFileSha256HexAsync(dlg.FileName);
            FileHashResultText.Text = $"File:    {System.IO.Path.GetFileName(dlg.FileName)}\nSHA-256: {sha}";
        }
    }

    private async void BtnCheckOllama_Click(object sender, RoutedEventArgs e)
    {
        OllamaStatusText.Text = "Checking local Ollama runtime at http://127.0.0.1:11434 ...";
        bool up = await _aiEngine.IsOllamaAvailableAsync();
        if (!up)
        {
            OllamaStatusText.Text = $"Ollama is not running locally.\nStart Ollama and run: ollama pull {_hardwareProfile.RecommendedOllamaModel}";
            return;
        }
        var models = await _aiEngine.ListLocalOllamaModelsAsync();
        OllamaStatusText.Text = models.Count > 0
            ? "Ollama ONLINE. Installed local models:\n• " + string.Join("\n• ", models)
            : $"Ollama ONLINE, no models pulled yet. Run: ollama pull {_hardwareProfile.RecommendedOllamaModel}";
    }

    private void ChkSpeakResponses_Changed(object sender, RoutedEventArgs e)
    {
        if (_aiEngine is null || _accessControl is null) return;
        bool val = ChkSpeakResponses.IsChecked == true;
        _aiEngine.SpeakResponses = val;
        _accessControl.SpeakResponsesPreference = val;
        _accessControl.SaveSettings();
    }

    private void PermissionToggle_Click(object sender, RoutedEventArgs e)
    {
        if (_accessControl is null) return;
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryA_Basic, ChkCatA.IsChecked == true);
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryB_DeviceOperations, ChkCatB.IsChecked == true);
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryC_PersonalInformation, ChkCatC.IsChecked == true);
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryD_SensitiveActions, ChkCatD.IsChecked == true);
        _accessControl.AllowScreenshotCapture = ChkAllowScreenshot.IsChecked == true;
        _accessControl.SaveSettings();
    }

    private void BtnPauseRemote_Click(object sender, RoutedEventArgs e)
    {
        if (_accessControl.IsLockdownActive)
        {
            System.Windows.MessageBox.Show("Emergency Lockdown is active. Use 'Restore Access (Windows Owner Auth)' in Security Centre.", "Lockdown Active", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        _accessControl.IsRemoteAccessPaused = !_accessControl.IsRemoteAccessPaused;
        ApplyLockdownUi();
    }

    private void BtnMinimizeTray_Click(object sender, RoutedEventArgs e) => Hide();

    private void BtnLockdown_Click(object sender, RoutedEventArgs e)
    {
        _accessControl.TriggerEmergencyLockdown("Owner triggered Emergency Lockdown from Windows Console");
        ApplyLockdownUi();
        RefreshHistory();
    }

    private void BtnRestoreLockdown_Click(object sender, RoutedEventArgs e)
    {
        if (!_accessControl.IsLockdownActive)
        {
            System.Windows.MessageBox.Show("Lockdown is not currently active.", "J.A.R.V.I.S. Security", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }

        if (_accessControl.RestoreFromLockdown())
        {
            ApplyLockdownUi();
            AppendTranscript("SECURITY", "[CONFIRMED] Owner verified via Windows Credential UI. Lockdown cleared; paired devices must establish a fresh authenticated session.");
            RefreshHistory();
        }
        else
        {
            AppendTranscript("SECURITY", "[DENIED] Windows owner verification was cancelled or failed. Emergency Lockdown remains active.");
        }
    }

    private static bool IsAutoStartRegistered()
    {
        const string runKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
        using var key = Registry.CurrentUser.OpenSubKey(runKeyPath, writable: false);
        return key?.GetValue("ProjectJARVISCompanion") is not null;
    }

    private void ChkAutoStart_Click(object sender, RoutedEventArgs e)
    {
        const string runKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
        using var key = Registry.CurrentUser.OpenSubKey(runKeyPath, writable: true);
        if (key is null) return;
        if (ChkAutoStart.IsChecked == true)
        {
            string exePath = Process.GetCurrentProcess().MainModule?.FileName ?? "";
            if (!string.IsNullOrEmpty(exePath)) key.SetValue("ProjectJARVISCompanion", $"\"{exePath}\"");
        }
        else
        {
            key.DeleteValue("ProjectJARVISCompanion", throwOnMissingValue: false);
        }
    }

    private void BtnDeleteLocationHistory_Click(object sender, RoutedEventArgs e)
    {
        var confirm = System.Windows.MessageBox.Show(
            "Permanently delete all encrypted location history records stored on this laptop?",
            "Confirm Delete Location History",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        int removed = _database.DeleteAllLocationHistory();
        _lastLaptopLocation = null;
        _lastPhoneLocation = null;
        System.Windows.MessageBox.Show($"Deleted {removed} encrypted location record(s).", "J.A.R.V.I.S. Privacy", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private void BtnDeleteMemory_Click(object sender, RoutedEventArgs e)
    {
        var confirm = System.Windows.MessageBox.Show(
            "Permanently delete all encrypted local AI memory entries?",
            "Confirm Delete Local Memory",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.Yes) return;

        _database.DeleteAllMemories();
        System.Windows.MessageBox.Show("All encrypted local AI memory records deleted.", "J.A.R.V.I.S. Privacy", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private void BtnRefreshHistory_Click(object sender, RoutedEventArgs e) => RefreshHistory();

    private void RefreshHistory()
    {
        ActivityHistoryList.Items.Clear();
        DashboardRecentList.Items.Clear();
        var logs = _database.GetActivityLogs(100);
        foreach (var entry in logs)
        {
            string verdict = entry.Allowed ? "ALLOW" : "DENY ";
            string line = $"[{entry.TimestampUtc.ToLocalTime():HH:mm:ss}] [{verdict}] {entry.Action}: {entry.Summary}";
            ActivityHistoryList.Items.Add($"[{entry.TimestampUtc.ToLocalTime():yyyy-MM-dd HH:mm:ss}] [{verdict}] [{entry.Category}] {entry.SourceDevice} -> {entry.Action}: {entry.Summary}");
            if (DashboardRecentList.Items.Count < 6) DashboardRecentList.Items.Add(line);
        }
    }
}
