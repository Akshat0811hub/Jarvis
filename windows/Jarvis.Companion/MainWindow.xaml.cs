using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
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
    private readonly LocalAiEngine _aiEngine;
    private readonly JarvisMeshServer _meshServer;

    private readonly HardwareProfile _hardwareProfile;
    private DeviceLocationReport? _lastLaptopLocation;
    private DeviceLocationReport? _lastPhoneLocation;
    private Forms.NotifyIcon? _trayIcon;
    private readonly DispatcherTimer _waveTimer;
    private double _wavePhase;

    public MainWindow()
    {
        InitializeComponent();

        string appData = System.IO.Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "ProjectJARVIS");

        _secretStore = new DpapiSecretStore(appData);
        _database = new JarvisDatabase(appData, _secretStore);
        _identityManager = new DeviceIdentityManager(_secretStore);
        _accessControl = new AccessControlEngine();
        _hardwareDetector = new HardwareDetector();
        _hardwareProfile = _hardwareDetector.Detect();

        _locationService = new WindowsLocationService(
            _identityManager.LocalIdentity.DeviceId,
            _identityManager.LocalIdentity.DeviceName,
            _database);

        _automationEngine = new DesktopAutomationEngine(_accessControl, _database, _hardwareDetector);
        _aiEngine = new LocalAiEngine { ActiveLocalModel = _hardwareProfile.RecommendedOllamaModel };
        _meshServer = new JarvisMeshServer(
            _identityManager,
            _accessControl,
            _database,
            _automationEngine,
            _locationService,
            _aiEngine,
            port: 8443);

        _meshServer.OnPairingApprovalRequested = HandlePairingApprovalAsync;
        _meshServer.OnConnectionStateChanged += (state, note) => Dispatcher.Invoke(() => UpdateConnectionBadge(state, note));
        _meshServer.OnPeerLocationUpdated += loc => Dispatcher.Invoke(() => UpdatePhoneLocationCard(loc));
        _accessControl.OnLockdownTriggered += reason => Dispatcher.Invoke(() =>
        {
            LockdownBanner.Visibility = Visibility.Visible;
            AppendTranscript("JARVIS SECURITY", $"EMERGENCY LOCKDOWN ACTIVATED: {reason}");
        });

        _meshServer.Start();

        PopulateInitialScreens();
        SetupSystemTray();

        _waveTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(70) };
        _waveTimer.Tick += (_, _) => DrawWaveform();
        _waveTimer.Start();

        Closing += MainWindow_Closing;
    }

    private void PopulateInitialScreens()
    {
        LaptopCardTitle.Text = $"{Environment.MachineName} (Windows)";
        WelcomeHardwareText.Text =
            $"OS:             {_hardwareProfile.OsCaption} ({_hardwareProfile.Architecture})\n" +
            $"Processor:      {_hardwareProfile.ProcessorName} ({_hardwareProfile.PhysicalCores}C/{_hardwareProfile.LogicalProcessors}T)\n" +
            $"Memory:         {_hardwareProfile.TotalRamGb} GB RAM\n" +
            $"Graphics:       {_hardwareProfile.GpuName} ({_hardwareProfile.GpuVramGb} GB VRAM)\n" +
            $"System Drive:   {_hardwareProfile.SystemDriveFreeGb} GB free / {_hardwareProfile.SystemDriveTotalGb} GB total\n" +
            $"LAN Endpoint:   {_hardwareProfile.LanIpAddress ?? "Not connected"}\n" +
            $"Private VPN:    {(_hardwareProfile.VpnIpAddress is not null ? $"{_hardwareProfile.VpnIpAddress} ({_hardwareProfile.VpnProvider})" : "Not detected (Install Tailscale/WireGuard for remote travel)")}\n" +
            $"Selected AI:    {_hardwareProfile.RecommendedAiTier} → {_hardwareProfile.RecommendedOllamaModel}";

        AiHardwareRecommendationText.Text =
            $"Detected {_hardwareProfile.TotalRamGb} GB RAM & {_hardwareProfile.GpuName}.\n" +
            $"Auto-selected tier: {_hardwareProfile.RecommendedAiTier}\n" +
            $"Recommended Local LLM (Ollama): {_hardwareProfile.RecommendedOllamaModel} | STT: {_hardwareProfile.RecommendedSttEngine}";

        AllowedFoldersText.Text = string.Join("\n", _automationEngine.AllowedFolders.Select(kv => $"• {kv.Key.ToUpperInvariant(),-12} → {kv.Value}"));

        AppendTranscript("JARVIS", $"Online on {Environment.MachineName}. Local-first mode active ({_hardwareProfile.RecommendedOllamaModel}). Ready for English, Hindi & Hinglish commands.");
        GenerateAndDisplayPairingOffer();
        RefreshPairedDevices();
        RefreshHistory();
    }

    private void SetupSystemTray()
    {
        _trayIcon = new Forms.NotifyIcon
        {
            Icon = System.Drawing.SystemIcons.Shield,
            Visible = true,
            Text = "J.A.R.V.I.S. Companion (Private AI Ecosystem)"
        };
        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Open JARVIS Dashboard", null, (_, _) => Dispatcher.Invoke(() => { Show(); WindowState = WindowState.Normal; Activate(); }));
        menu.Items.Add("Pause Remote Access", null, (_, _) => Dispatcher.Invoke(() => BtnPauseRemote_Click(this, new RoutedEventArgs())));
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
    }

    private void ShutdownCompletely()
    {
        _waveTimer.Stop();
        _meshServer.Dispose();
        if (_trayIcon is not null)
        {
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
        }
        System.Windows.Application.Current.Shutdown();
    }

    private void DrawWaveform()
    {
        WaveformCanvas.Children.Clear();
        _wavePhase += 0.25;
        int bars = 18;
        double spacing = WaveformCanvas.Width / bars;
        for (int i = 0; i < bars; i++)
        {
            double h = 6 + (Math.Sin(_wavePhase + i * 0.55) + 1) * 11;
            var rect = new System.Windows.Shapes.Rectangle
            {
                Width = 4,
                Height = h,
                RadiusX = 2,
                RadiusY = 2,
                Fill = (System.Windows.Media.Brush)FindResource("ElectricCyanBrush")
            };
            Canvas.SetLeft(rect, i * spacing + 3);
            Canvas.SetTop(rect, (WaveformCanvas.Height - h) / 2);
            WaveformCanvas.Children.Add(rect);
        }
    }

    private void Nav_Click(object sender, RoutedEventArgs e)
    {
        if (sender is System.Windows.Controls.Button btn && btn.Tag is string tag)
        {
            SwitchScreen(tag);
        }
    }

    private void SwitchScreen(string tag)
    {
        UIElement[] screens =
        [
            ScreenWelcome, ScreenPairing, ScreenAssistant, ScreenConnections, ScreenLocation,
            ScreenRemoteControl, ScreenFiles, ScreenAiModels, ScreenSecurity, ScreenPrivacy, ScreenHistory
        ];
        foreach (var s in screens) s.Visibility = Visibility.Collapsed;

        switch (tag)
        {
            case "Welcome": ScreenWelcome.Visibility = Visibility.Visible; TopScreenTitle.Text = "Welcome & Hardware Readiness"; break;
            case "Pairing": ScreenPairing.Visibility = Visibility.Visible; TopScreenTitle.Text = "Secure Device Pairing"; break;
            case "Assistant": ScreenAssistant.Visibility = Visibility.Visible; TopScreenTitle.Text = "Assistant Dashboard"; break;
            case "Connections": ScreenConnections.Visibility = Visibility.Visible; TopScreenTitle.Text = "Device Connection Manager"; RefreshPairedDevices(); break;
            case "Location": ScreenLocation.Visibility = Visibility.Visible; TopScreenTitle.Text = "Two-Way Live Location & Find My Devices"; break;
            case "RemoteControl": ScreenRemoteControl.Visibility = Visibility.Visible; TopScreenTitle.Text = "Remote Phone Control (OnePlus 13)"; break;
            case "Files": ScreenFiles.Visibility = Visibility.Visible; TopScreenTitle.Text = "Secure Encrypted File Sharing"; break;
            case "AiModels": ScreenAiModels.Visibility = Visibility.Visible; TopScreenTitle.Text = "Local-First AI Model Manager"; break;
            case "Security": ScreenSecurity.Visibility = Visibility.Visible; TopScreenTitle.Text = "Privacy & Cybersecurity Centre"; break;
            case "Privacy": ScreenPrivacy.Visibility = Visibility.Visible; TopScreenTitle.Text = "Privacy Settings & Data Controls"; break;
            case "History": ScreenHistory.Visibility = Visibility.Visible; TopScreenTitle.Text = "Activity & Security Audit History"; RefreshHistory(); break;
        }
    }

    private void GoToPairing_Click(object sender, RoutedEventArgs e) => SwitchScreen("Pairing");
    private void GoToAssistant_Click(object sender, RoutedEventArgs e) => SwitchScreen("Assistant");

    private void GenerateAndDisplayPairingOffer()
    {
        var offer = _meshServer.GenerateNewPairingOffer();
        PairingCodeText.Text = offer.OneTimeCode;
        PairingEndpointsText.Text =
            $"Device ID: {offer.DeviceId}\n" +
            $"LAN Endpoint: {(offer.LanEndpoint is not null ? $"http://{offer.LanEndpoint}:{offer.Port}" : "Not connected")}\n" +
            $"Private VPN Endpoint: {(offer.VpnEndpoint is not null ? $"http://{offer.VpnEndpoint}:{offer.Port}" : "Not connected (Install Tailscale for remote travel)")}";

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
                $"Pairing Request from:\n\nDevice: {candidate.DeviceName} ({candidate.Platform})\nID: {candidate.DeviceId}\nIP: {candidate.LastKnownLanEndpoint}\n\nApprove permanent encrypted pairing?",
                "JARVIS Mutual Device Pairing",
                MessageBoxButton.YesNo,
                MessageBoxImage.Question);
            tcs.SetResult(res == MessageBoxResult.Yes);
            if (res == MessageBoxResult.Yes) RefreshPairedDevices();
        });
        return tcs.Task;
    }

    private void UpdateConnectionBadge(ConnectionState state, string note)
    {
        SidebarConnStatusText.Text = $"● {state}";
        SidebarMeshInfoText.Text = note;
        SidebarConnStatusText.Foreground = state is ConnectionState.ConnectedLocally or ConnectionState.ConnectedRemotely
            ? (System.Windows.Media.Brush)FindResource("SuccessBrush")
            : state is ConnectionState.AccessDenied or ConnectionState.AuthRequired
                ? (System.Windows.Media.Brush)FindResource("DangerBrush")
                : (System.Windows.Media.Brush)FindResource("WarningBrush");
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
        var intent = _aiEngine.RouteCommand(input);

        if (intent.Action == "ai.chat")
        {
            string reply = await _aiEngine.GenerateLocalResponseAsync(intent.OriginalText);
            AppendTranscript("JARVIS", reply);
            _aiEngine.SpeakAsync(reply);
            return;
        }

        if (intent.Target == TargetDevice.Android)
        {
            var peer = _database.GetAllPairedDevices().FirstOrDefault(d => !d.IsRevoked && d.Platform == "Android");
            if (peer is null)
            {
                AppendTranscript("JARVIS", "No paired OnePlus 13 found. Pair your phone in Device Pairing first.");
                return;
            }

            bool sent = await _meshServer.SendCommandToPeerAsync(peer.DeviceId, new CommandRequest(Guid.NewGuid().ToString("N"), intent.Action, intent.Parameters));
            if (intent.Action == "location.get")
            {
                SwitchScreen("Location");
                var phoneLoc = _meshServer.GetAllLatestPeerLocations().FirstOrDefault();
                string msg = sent
                    ? "Requested live GPS refresh from OnePlus 13." + (phoneLoc is not null ? $" Last known: {phoneLoc.Latitude:F5}, {phoneLoc.Longitude:F5}" : "")
                    : phoneLoc is not null
                        ? $"OnePlus 13 offline. Last known location ({phoneLoc.Status}): {phoneLoc.Latitude:F5}, {phoneLoc.Longitude:F5}"
                        : "OnePlus 13 is not currently connected to the live tunnel. Tap 'Connect / Reconnect' on your phone.";
                AppendTranscript("JARVIS", msg);
                _aiEngine.SpeakAsync(msg);
                return;
            }

            string reply = sent
                ? $"Sent encrypted command '{intent.Action}' to {peer.DeviceName}."
                : $"{peer.DeviceName} is currently disconnected. Tap 'Connect / Reconnect' in JARVIS on your OnePlus 13.";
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
            var confirm = System.Windows.MessageBox.Show(
                $"Sensitive Action (Category D):\n\nAction: {intent.Action}\nConfirm execution?",
                "JARVIS Explicit Confirmation Required",
                MessageBoxButton.YesNo,
                MessageBoxImage.Warning);

            if (confirm == MessageBoxResult.Yes)
            {
                var confirmedReq = req with { UserConfirmed = true, ConfirmationToken = res.ConfirmationToken };
                res = await _automationEngine.ExecuteAsync(confirmedReq, Environment.MachineName, false);
            }
            else
            {
                AppendTranscript("JARVIS", $"Cancelled sensitive action '{intent.Action}'.");
                return;
            }
        }

        AppendTranscript("JARVIS", res.Message);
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
            $"This Laptop ({_identityManager.LocalIdentity.DeviceId}) • Port 8443\n" +
            $"Local LAN IP: {lan ?? "Disconnected"} | Private VPN IP: {(vpn is not null ? $"{vpn} ({vpnProv})" : "Not Connected")}";

        PairedDevicesList.Items.Clear();
        foreach (var d in _database.GetAllPairedDevices())
        {
            string status = d.IsRevoked ? "REVOKED" : "AUTHORIZED";
            PairedDevicesList.Items.Add($"{d.DeviceId} | {d.DeviceName} ({d.Platform}) | {status} | Last seen: {d.LastSeenUtc?.ToLocalTime():g}");
        }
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
        LaptopFindMyDetails.Text =
            $"Status: {_lastLaptopLocation.Status}\n" +
            $"Coordinates: {(_lastLaptopLocation.Latitude.HasValue ? $"{_lastLaptopLocation.Latitude:F6}, {_lastLaptopLocation.Longitude:F6}" : "Unavailable")}\n" +
            $"Accuracy: {(_lastLaptopLocation.AccuracyMeters.HasValue ? $"±{_lastLaptopLocation.AccuracyMeters} m" : "N/A")}\n" +
            $"Provider: {_lastLaptopLocation.Provider}\n" +
            $"Updated: {_lastLaptopLocation.TimestampUtc.ToLocalTime():g}\n" +
            $"Note: {_lastLaptopLocation.Note}";
    }

    private void UpdatePhoneLocationCard(DeviceLocationReport loc)
    {
        _lastPhoneLocation = loc;
        PhoneFindMyDetails.Text =
            $"Status: {loc.Status}\n" +
            $"Coordinates: {(loc.Latitude.HasValue ? $"{loc.Latitude:F6}, {loc.Longitude:F6}" : "Unavailable")}\n" +
            $"Accuracy: {(loc.AccuracyMeters.HasValue ? $"±{loc.AccuracyMeters} m" : "N/A")}\n" +
            $"Battery: {(loc.BatteryPercent.HasValue ? $"{loc.BatteryPercent}%" : "Unknown")}\n" +
            $"Updated: {loc.TimestampUtc.ToLocalTime():g}";
    }

    private async void BtnLocatePhone_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("location.get", new());
    private async void BtnRingPhone_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("device.ring", new());
    private async void BtnLockPhone_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("device.lock", new());
    private async void BtnPhoneBattery_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("system.battery", new());
    private async void BtnPhoneNotifications_Click(object sender, RoutedEventArgs e) => await SendPhoneCommandAsync("notify.summaries", new());

    private async void BtnSendPhoneNotification_Click(object sender, RoutedEventArgs e)
    {
        string msg = TxtPhoneNotifyMessage.Text.Trim();
        if (string.IsNullOrWhiteSpace(msg)) return;
        await SendPhoneCommandAsync("notify.send", new() { ["title"] = "JARVIS Windows", ["message"] = msg });
        TxtPhoneNotifyMessage.Clear();
    }

    private async Task SendPhoneCommandAsync(string action, Dictionary<string, string> parameters)
    {
        var peer = _database.GetAllPairedDevices().FirstOrDefault(d => !d.IsRevoked && d.Platform == "Android");
        if (peer is null)
        {
            RemotePhoneResultText.Text = "No paired OnePlus 13 found. Pair your phone first in Device Pairing.";
            return;
        }

        bool sent = await _meshServer.SendCommandToPeerAsync(peer.DeviceId, new CommandRequest(Guid.NewGuid().ToString("N"), action, parameters));
        RemotePhoneResultText.Text = sent
            ? $"Sent encrypted command '{action}' to {peer.DeviceName}."
            : $"{peer.DeviceName} is currently offline or not connected to the live WebSocket tunnel.";
    }

    private void BtnMapLaptop_Click(object sender, RoutedEventArgs e) => OpenOsmMap(_lastLaptopLocation);
    private void BtnMapPhone_Click(object sender, RoutedEventArgs e) => OpenOsmMap(_lastPhoneLocation);

    private static void OpenOsmMap(DeviceLocationReport? loc)
    {
        if (loc is null || !loc.Latitude.HasValue || !loc.Longitude.HasValue)
        {
            System.Windows.MessageBox.Show("No verified coordinates available yet. Click 'Locate Now' first.", "JARVIS Location", MessageBoxButton.OK, MessageBoxImage.Information);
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
            FileHashResultText.Text = $"File: {System.IO.Path.GetFileName(dlg.FileName)}\nSHA-256: {sha}";
        }
    }

    private async void BtnCheckOllama_Click(object sender, RoutedEventArgs e)
    {
        OllamaStatusText.Text = "Checking local Ollama runtime at http://127.0.0.1:11434 ...";
        bool up = await _aiEngine.IsOllamaAvailableAsync();
        if (!up)
        {
            OllamaStatusText.Text = $"Ollama is not running locally.\nInstall Ollama from https://ollama.com and run:\n  ollama pull {_hardwareProfile.RecommendedOllamaModel}";
            return;
        }
        var models = await _aiEngine.ListLocalOllamaModelsAsync();
        OllamaStatusText.Text = models.Count > 0
            ? $"Ollama ONLINE. Installed local models:\n• " + string.Join("\n• ", models)
            : $"Ollama ONLINE, no models pulled yet. Run: ollama pull {_hardwareProfile.RecommendedOllamaModel}";
    }

    private void ChkSpeakResponses_Changed(object sender, RoutedEventArgs e)
    {
        if (_aiEngine is not null)
            _aiEngine.SpeakResponses = ChkSpeakResponses.IsChecked == true;
    }

    private void PermissionToggle_Click(object sender, RoutedEventArgs e)
    {
        if (_accessControl is null) return;
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryA_Basic, ChkCatA.IsChecked == true);
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryB_DeviceOperations, ChkCatB.IsChecked == true);
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryC_PersonalInformation, ChkCatC.IsChecked == true);
        _accessControl.SetCategoryEnabled(PermissionCategory.CategoryD_SensitiveActions, ChkCatD.IsChecked == true);
        _accessControl.AllowScreenshotCapture = ChkAllowScreenshot.IsChecked == true;
    }

    private void BtnPauseRemote_Click(object sender, RoutedEventArgs e)
    {
        _accessControl.IsRemoteAccessPaused = !_accessControl.IsRemoteAccessPaused;
        BtnPauseRemote.Content = _accessControl.IsRemoteAccessPaused ? "Resume Remote Access" : "Pause Remote Access";
        UpdateConnectionBadge(_accessControl.IsRemoteAccessPaused ? ConnectionState.Offline : _meshServer.CurrentPeerState,
            _accessControl.IsRemoteAccessPaused ? "Remote access paused by owner" : "Remote access active");
    }

    private void BtnMinimizeTray_Click(object sender, RoutedEventArgs e) => Hide();

    private void BtnLockdown_Click(object sender, RoutedEventArgs e)
    {
        _accessControl.TriggerEmergencyLockdown("Owner triggered Emergency Lockdown from Windows UI");
        LockdownBanner.Visibility = Visibility.Visible;
        RefreshHistory();
    }

    private void BtnRestoreLockdown_Click(object sender, RoutedEventArgs e)
    {
        var res = System.Windows.MessageBox.Show(
            "Owner Authentication: Restore remote access from Emergency Lockdown?\nPaired devices will need to re-authenticate new sessions.",
            "Restore JARVIS Remote Access",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);
        if (res == MessageBoxResult.Yes && _accessControl.RestoreFromLockdown(null))
        {
            LockdownBanner.Visibility = Visibility.Collapsed;
            AppendTranscript("JARVIS SECURITY", "Lockdown cleared by owner. Devices may establish new authenticated sessions.");
        }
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
        int removed = _database.DeleteAllLocationHistory();
        System.Windows.MessageBox.Show($"Deleted {removed} encrypted location record(s).", "JARVIS Privacy", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private void BtnDeleteMemory_Click(object sender, RoutedEventArgs e)
    {
        _database.DeleteAllMemories();
        System.Windows.MessageBox.Show("All encrypted local AI memory records deleted.", "JARVIS Privacy", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private void BtnRefreshHistory_Click(object sender, RoutedEventArgs e) => RefreshHistory();

    private void RefreshHistory()
    {
        ActivityHistoryList.Items.Clear();
        foreach (var entry in _database.GetActivityLogs(100))
        {
            string verdict = entry.Allowed ? "ALLOW" : "DENY ";
            ActivityHistoryList.Items.Add($"[{entry.TimestampUtc.ToLocalTime():yyyy-MM-dd HH:mm:ss}] [{verdict}] [{entry.Category}] {entry.SourceDevice} -> {entry.Action}: {entry.Summary}");
        }
    }
}
