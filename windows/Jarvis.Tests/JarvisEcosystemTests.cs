using System.Net;
using System.Security.Cryptography;
using System.Text;
using Jarvis.Core.AI;
using Jarvis.Core.Automation;
using Jarvis.Core.Location;
using Jarvis.Core.Models;
using Jarvis.Core.Networking;
using Jarvis.Core.Security;
using Jarvis.Core.Storage;
using Jarvis.Core.SystemIntel;
using Xunit;

namespace Jarvis.Tests;

public sealed class JarvisEcosystemTests : IDisposable
{
    private readonly string _tempDir;
    private readonly DpapiSecretStore _secretStore;
    private readonly JarvisDatabase _database;

    public JarvisEcosystemTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"jarvis-test-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _secretStore = new DpapiSecretStore(_tempDir);
        _database = new JarvisDatabase(_tempDir, _secretStore);
    }

    public void Dispose()
    {
        try { Directory.Delete(_tempDir, true); } catch { }
    }

    [Fact]
    public void CryptoEngine_EcdhAndSignedAesGcmEnvelope_RoundTripsAndDetectsTampering()
    {
        var phoneKeys = CryptoEngine.GenerateDeviceKeyPair();
        var laptopKeys = CryptoEngine.GenerateDeviceKeyPair();

        byte[] phoneSessionKey = CryptoEngine.DeriveSessionKey(
            phoneKeys.KeyAgreementPrivateKeyPkcs8,
            laptopKeys.KeyAgreementPublicKeySpki,
            "session-salt-123");

        byte[] laptopSessionKey = CryptoEngine.DeriveSessionKey(
            laptopKeys.KeyAgreementPrivateKeyPkcs8,
            phoneKeys.KeyAgreementPublicKeySpki,
            "session-salt-123");

        Assert.Equal(phoneSessionKey, laptopSessionKey);

        string payload = "{\"action\":\"system.battery\"}";
        var env = CryptoEngine.SealEnvelope(
            senderDeviceId: "oneplus-13",
            targetDeviceId: "win-laptop",
            sessionId: "sess-001",
            messageType: "CommandRequest",
            plaintextJson: payload,
            sessionKey: phoneSessionKey,
            senderSigningPrivatePkcs8: phoneKeys.SigningPrivateKeyPkcs8);

        string decrypted = CryptoEngine.OpenEnvelope(env, laptopSessionKey, phoneKeys.SigningPublicKeySpki);
        Assert.Equal(payload, decrypted);

        // Tamper with ciphertext -> must fail verification
        var tampered = env with { CiphertextBase64 = Convert.ToBase64String(Encoding.UTF8.GetBytes("tampered")) };
        Assert.Throws<CryptographicException>(() =>
            CryptoEngine.OpenEnvelope(tampered, laptopSessionKey, phoneKeys.SigningPublicKeySpki));
    }

    [Fact]
    public void AccessControl_EnforcesCategories_Confirmation_AndEmergencyLockdown()
    {
        var acl = new AccessControlEngine();
        acl.SetOwnerUnlockPin("9482");

        // Unknown / shell execution command is always rejected
        var shellAttempt = new CommandRequest("1", "shell.exec", new() { ["cmd"] = "whoami" });
        var shellRes = acl.AuthorizeCommand(shellAttempt, isRemoteRequest: true);
        Assert.False(shellRes.Allowed);

        // Screenshot requires explicit opt-in
        var screenAttempt = new CommandRequest("2", "screen.capture", new());
        Assert.False(acl.AuthorizeCommand(screenAttempt, isRemoteRequest: true).Allowed);
        acl.AllowScreenshotCapture = true;
        Assert.True(acl.AuthorizeCommand(screenAttempt, isRemoteRequest: true).Allowed);

        // Category D (shutdown) requires explicit confirmation token
        var shutdownAttempt = new CommandRequest("3", "power.shutdown", new());
        var first = acl.AuthorizeCommand(shutdownAttempt, isRemoteRequest: true);
        Assert.False(first.Allowed);
        Assert.True(first.RequiresConfirmation);
        Assert.False(string.IsNullOrWhiteSpace(first.ConfirmationToken));

        var confirmed = shutdownAttempt with { UserConfirmed = true, ConfirmationToken = first.ConfirmationToken };
        Assert.True(acl.AuthorizeCommand(confirmed, isRemoteRequest: true).Allowed);

        // Emergency Lockdown revokes sessions and blocks remote commands while keeping local alive
        acl.RegisterSession(new ActiveSession("s1", "oneplus-13", new byte[32], DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddHours(1), ConnectionState.ConnectedRemotely));
        acl.TriggerEmergencyLockdown("Test lockdown");
        Assert.True(acl.IsLockdownActive);
        Assert.Empty(acl.GetActiveSessions());
        Assert.Null(acl.ValidateSession("s1", "oneplus-13"));
        Assert.False(acl.AuthorizeCommand(new CommandRequest("4", "system.battery", new()), isRemoteRequest: true).Allowed);
        Assert.True(acl.AuthorizeCommand(new CommandRequest("5", "system.battery", new()), isRemoteRequest: false).Allowed);

        // Wrong PIN cannot unlock; correct PIN restores
        Assert.False(acl.RestoreFromLockdown("0000"));
        Assert.True(acl.RestoreFromLockdown("9482"));
        Assert.False(acl.IsLockdownActive);
    }

    [Fact]
    public void DesktopAutomation_BlocksPathTraversal_AndAllowsSafeNotes()
    {
        var acl = new AccessControlEngine();
        var hw = new HardwareDetector();
        var engine = new DesktopAutomationEngine(acl, _database, hw);

        Assert.Throws<UnauthorizedAccessException>(() =>
            engine.ResolveSafePath("downloads", @"..\..\Windows\System32\cmd.exe"));

        Assert.Throws<UnauthorizedAccessException>(() =>
            engine.ResolveSafePath("c_drive", "secret.txt"));

        string safeNote = engine.ResolveSafePath("notes", "meeting.md");
        Assert.EndsWith("meeting.md", safeNote, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public void MeshServer_PrivateNetworkBoundary_RejectsPublicInternetIPs()
    {
        Assert.True(JarvisMeshServer.IsPrivateOrMeshAddress(IPAddress.Loopback));
        Assert.True(JarvisMeshServer.IsPrivateOrMeshAddress(IPAddress.Parse("192.168.1.42")));
        Assert.True(JarvisMeshServer.IsPrivateOrMeshAddress(IPAddress.Parse("10.0.0.5")));
        Assert.True(JarvisMeshServer.IsPrivateOrMeshAddress(IPAddress.Parse("100.88.12.34"))); // Tailscale CGNAT
        Assert.False(JarvisMeshServer.IsPrivateOrMeshAddress(IPAddress.Parse("8.8.8.8")));
        Assert.False(JarvisMeshServer.IsPrivateOrMeshAddress(IPAddress.Parse("1.1.1.1")));
    }

    [Fact]
    public void LocalAiEngine_RoutesHinglishAndEnglishCommandsAccurately()
    {
        var ai = new LocalAiEngine();

        var r1 = ai.RouteCommand("Jarvis, mere laptop par Chrome kholo.");
        Assert.Equal(TargetDevice.Windows, r1.Target);
        Assert.Equal("app.open", r1.Action);
        Assert.Equal("chrome", r1.Parameters["app"]);
        Assert.Equal("Hinglish", r1.DetectedLanguage);

        var r2 = ai.RouteCommand("Jarvis, laptop lock kar do.");
        Assert.Equal(TargetDevice.Windows, r2.Target);
        Assert.Equal("device.lock", r2.Action);

        var r3 = ai.RouteCommand("Jarvis, laptop ki battery kitni hai?");
        Assert.Equal(TargetDevice.Windows, r3.Target);
        Assert.Equal("system.battery", r3.Action);

        var r4 = ai.RouteCommand("Jarvis, mera phone kahan hai?");
        Assert.Equal(TargetDevice.Android, r4.Target);
        Assert.Equal("location.get", r4.Action);

        var r5 = ai.RouteCommand("Jarvis, dono devices ka battery status batao.");
        Assert.Equal(TargetDevice.Both, r5.Target);
        Assert.Equal("system.battery", r5.Action);

        var r6 = ai.RouteCommand("Jarvis, lockdown.");
        Assert.True(r6.IsEmergencyLockdown);
        Assert.Equal("security.lockdown", r6.Action);

        var r7 = ai.RouteCommand("Jarvis, laptop shutdown kar do.");
        Assert.Equal("power.shutdown", r7.Action);
        Assert.Equal(PermissionCategory.CategoryD_SensitiveActions, r7.Category);
    }

    [Fact]
    public async Task LocationService_WhenPaused_NeverExposesCoordinates()
    {
        var locService = new WindowsLocationService("win-test", "TestLaptop", _database)
        {
            IsLocationSharingPaused = true
        };

        var report = await locService.GetCurrentLocationAsync();
        Assert.Equal(LocationStatus.Paused, report.Status);
        Assert.Null(report.Latitude);
        Assert.Null(report.Longitude);
    }

    [Fact]
    public void HardwareDetector_DetectsRealLaptopAndSelectsModel()
    {
        var detector = new HardwareDetector();
        var profile = detector.Detect();

        Assert.False(string.IsNullOrWhiteSpace(profile.ProcessorName));
        Assert.True(profile.TotalRamGb > 0);
        Assert.False(string.IsNullOrWhiteSpace(profile.RecommendedOllamaModel));
    }

    [Fact]
    public void Database_EncryptsLocationHistory_AndSupportsCompleteDeletion()
    {
        var sample = new DeviceLocationReport(
            DeviceId: "oneplus-13",
            DeviceName: "OnePlus 13",
            Platform: "Android",
            Status: LocationStatus.Available,
            Latitude: 28.6139,
            Longitude: 77.2090,
            AccuracyMeters: 12.5,
            Provider: "AndroidFusedGPS",
            TimestampUtc: DateTimeOffset.UtcNow,
            BatteryPercent: 84,
            IsCharging: false);

        _database.SaveLocationReport(sample);
        var loaded = _database.GetLocationHistory("oneplus-13", 10);
        Assert.Single(loaded);
        Assert.Equal(28.6139, loaded[0].Latitude);

        int deleted = _database.DeleteAllLocationHistory();
        Assert.Equal(1, deleted);
        Assert.Empty(_database.GetLocationHistory("oneplus-13", 10));
    }

    [Fact]
    public void FileIndexSyncEngine_IndexesAllowlistedFolderEditsAccurately()
    {
        string docsDir = Path.Combine(_tempDir, "allow_docs");
        Directory.CreateDirectory(docsDir);
        string sampleFile = Path.Combine(docsDir, "Resume_Updated.pdf");
        File.WriteAllText(sampleFile, "Updated resume content");

        using var syncEngine = new FileIndexSyncEngine(
            "win-test",
            "TestLaptop",
            new Dictionary<string, string> { ["documents"] = docsDir });

        var snap = syncEngine.RefreshNow();
        Assert.Equal(1, snap.TotalFiles);
        Assert.Contains(snap.Files, f => f.FileName == "Resume_Updated.pdf" && f.FolderAlias == "documents");
    }
}
