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

    [Fact]
    public void AccessControl_LockdownPersistsAcrossRestart_BlocksSessions_AndRequiresOwnerVerification()
    {
        bool allowOwnerAuth = false;
        var aclBeforeRestart = new AccessControlEngine(_secretStore, _ => allowOwnerAuth);
        aclBeforeRestart.TriggerEmergencyLockdown("Owner triggered lockdown test");
        Assert.True(aclBeforeRestart.IsLockdownActive);

        // Simulate full app restart by instantiating a brand-new AccessControlEngine against the same DPAPI store
        var aclAfterRestart = new AccessControlEngine(_secretStore, _ => allowOwnerAuth);
        Assert.True(aclAfterRestart.IsLockdownActive);
        Assert.True(aclAfterRestart.IsRemoteAccessPaused);

        // Registering a new session must fail while lockdown is active
        Assert.Throws<UnauthorizedAccessException>(() =>
            aclAfterRestart.RegisterSession(new ActiveSession("s2", "oneplus-13", new byte[32], DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddHours(1), ConnectionState.ConnectedLocally)));

        // Remote commands blocked; local commands preserved
        Assert.False(aclAfterRestart.AuthorizeCommand(new CommandRequest("c1", "system.battery", new()), isRemoteRequest: true).Allowed);
        Assert.True(aclAfterRestart.AuthorizeCommand(new CommandRequest("c2", "system.battery", new()), isRemoteRequest: false).Allowed);

        // Denied owner verification cannot clear lockdown
        Assert.False(aclAfterRestart.RestoreFromLockdown());
        Assert.True(aclAfterRestart.IsLockdownActive);

        // Approved OS owner verification clears lockdown and persists the cleared state
        allowOwnerAuth = true;
        Assert.True(aclAfterRestart.RestoreFromLockdown());
        Assert.False(aclAfterRestart.IsLockdownActive);

        var aclAfterRestoreRestart = new AccessControlEngine(_secretStore, _ => false);
        Assert.False(aclAfterRestoreRestart.IsLockdownActive);
    }

    [Fact]
    public async Task LocationService_PausePersistsAcrossRestart()
    {
        var svc1 = new WindowsLocationService("win-test", "TestLaptop", _database, _secretStore)
        {
            IsLocationSharingPaused = true
        };
        Assert.True(svc1.IsLocationSharingPaused);

        // Simulate restart
        var svc2 = new WindowsLocationService("win-test", "TestLaptop", _database, _secretStore);
        Assert.True(svc2.IsLocationSharingPaused);

        var report = await svc2.GetCurrentLocationAsync();
        Assert.Equal(LocationStatus.Paused, report.Status);
        Assert.Null(report.Latitude);
    }

    [Fact]
    public async Task OtaReleaseManager_SelectsHighestVersionNotNewestTimestamp_AndVerifiesSignature()
    {
        string otaDir = Path.Combine(_tempDir, "ota");
        Directory.CreateDirectory(otaDir);

        string higherPath = Path.Combine(otaDir, "JARVIS-Android-1.6.0-signed.apk");
        string lowerNewerPath = Path.Combine(otaDir, "JARVIS-Android-1.4.0-signed.apk");
        File.WriteAllText(higherPath, "APK-1.6.0-BINARY");
        File.SetLastWriteTimeUtc(higherPath, DateTime.UtcNow.AddHours(-2));
        File.WriteAllText(lowerNewerPath, "APK-1.4.0-BINARY");
        File.SetLastWriteTimeUtc(lowerNewerPath, DateTime.UtcNow); // Newer timestamp, lower version!

        var keys = CryptoEngine.GenerateDeviceKeyPair();
        var mgr = new OtaReleaseManager([otaDir]);
        var manifest = await mgr.GetSignedLatestManifestAsync(keys.SigningPrivateKeyPkcs8);

        Assert.NotNull(manifest);
        Assert.Equal("1.6.0", manifest!.VersionName);
        Assert.Equal(10600, manifest.VersionCode);
        Assert.True(OtaReleaseManager.VerifyManifestSignature(manifest, keys.SigningPublicKeySpki));

        // Tampered manifest must fail signature verification
        var tampered = manifest with { VersionName = "9.9.9" };
        Assert.False(OtaReleaseManager.VerifyManifestSignature(tampered, keys.SigningPublicKeySpki));

        // Exact artifact lookup by ID
        var artifact = await mgr.FindArtifactByIdAsync(manifest.ArtifactId);
        Assert.NotNull(artifact);
        Assert.Equal("JARVIS-Android-1.6.0-signed.apk", artifact!.Name);
    }

    [Fact]
    public async Task AiVision_IsRegisteredInCategoryA_AndRejectsEmptyImage()
    {
        var acl = new AccessControlEngine(_secretStore, _ => true);
        var decision = acl.AuthorizeCommand(new CommandRequest("v1", "ai.vision", new() { ["prompt"] = "What is this?" }), isRemoteRequest: true);
        Assert.True(decision.Allowed);
        Assert.False(decision.RequiresConfirmation);

        // Disabling Category A must deny ai.vision
        acl.SetCategoryEnabled(PermissionCategory.CategoryA_Basic, false);
        Assert.False(acl.AuthorizeCommand(new CommandRequest("v1b", "ai.vision", new()), isRemoteRequest: true).Allowed);
        acl.SetCategoryEnabled(PermissionCategory.CategoryA_Basic, true);

        // Must be blocked under Emergency Lockdown
        acl.TriggerEmergencyLockdown("Vision lockdown test");
        Assert.False(acl.AuthorizeCommand(new CommandRequest("v2", "ai.vision", new()), isRemoteRequest: true).Allowed);

        var ai = new LocalAiEngine();
        string emptyResp = await ai.AnalyzeImageAsync("What is this?", "");
        Assert.Contains("No image data", emptyResp, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public async Task NotificationQueue_DeduplicatesCancelsAndEnforcesSessionExpiry()
    {
        var acl = new AccessControlEngine(_secretStore, _ => true);
        // Expired session must be rejected cleanly
        var expired = new ActiveSession("s-exp", "oneplus-13", new byte[32], DateTimeOffset.UtcNow.AddHours(-2), DateTimeOffset.UtcNow.AddMinutes(-1), ConnectionState.ConnectedLocally);
        acl.RegisterSession(expired);
        Assert.Null(acl.ValidateSession("s-exp", "oneplus-13"));

        // Offline notification queue: queues when offline, deduplicates by alertId, supports cancel
        var identity = new DeviceIdentityManager(_secretStore);
        var detector = new HardwareDetector();
        var auto = new DesktopAutomationEngine(acl, _database, detector);
        var loc = new WindowsLocationService(identity.LocalIdentity.DeviceId, identity.LocalIdentity.DeviceName, _database, _secretStore);
        var ai = new LocalAiEngine();
        using var server = new JarvisMeshServer(identity, acl, _database, auto, loc, ai, port: 18443);

        var first = await server.QueueOrSendNotificationAsync("oneplus-13", "Test", "Hello Watch", "Test", expiryMinutes: 10, explicitAlertId: "alert-stable-1");
        Assert.Equal("Queued", first.Status);

        var dup = await server.QueueOrSendNotificationAsync("oneplus-13", "Test", "Hello Watch", "Test", expiryMinutes: 10, explicitAlertId: "alert-stable-1");
        Assert.Equal(first.AlertId, dup.AlertId);
        Assert.Single(server.GetNotificationTimeline());

        Assert.True(server.CancelQueuedNotification("alert-stable-1"));
        Assert.Equal("Cancelled", server.GetNotificationTimeline().First().Status);
    }

    [Fact]
    public async Task FileOperations_SearchDeleteConfirmationAndHandoff_WorkSafely()
    {
        var acl = new AccessControlEngine(_secretStore, _ => true);
        var detector = new HardwareDetector();
        var auto = new DesktopAutomationEngine(acl, _database, detector);

        var createRes = await auto.ExecuteAsync(
            new CommandRequest("c-note", "files.create_note", new() { ["title"] = "JarvisDeleteTestNote", ["content"] = "temp" }),
            "TestDevice",
            isRemoteRequest: false);
        Assert.True(createRes.Success);

        var searchRes = await auto.ExecuteAsync(
            new CommandRequest("c-search", "files.search", new() { ["folder"] = "all", ["query"] = "JarvisDeleteTestNote" }),
            "TestDevice",
            isRemoteRequest: false);
        Assert.True(searchRes.Success);
        Assert.Contains("JarvisDeleteTestNote", searchRes.Message);

        // Delete MUST require Category D confirmation first
        var unconfirmed = await auto.ExecuteAsync(
            new CommandRequest("c-del-1", "files.delete", new() { ["folder"] = "notes", ["file"] = "JarvisDeleteTestNote.md" }),
            "TestDevice",
            isRemoteRequest: true);
        Assert.False(unconfirmed.Success);
        Assert.True(unconfirmed.RequiresConfirmation);
        Assert.False(string.IsNullOrWhiteSpace(unconfirmed.ConfirmationToken));

        var confirmed = await auto.ExecuteAsync(
            new CommandRequest("c-del-2", "files.delete", new() { ["folder"] = "notes", ["file"] = "JarvisDeleteTestNote.md" }, UserConfirmed: true, ConfirmationToken: unconfirmed.ConfirmationToken),
            "TestDevice",
            isRemoteRequest: true);
        Assert.True(confirmed.Success);
        Assert.Contains("Deleted file", confirmed.Message);

        var handoffRes = await auto.ExecuteAsync(
            new CommandRequest("c-ho", "handoff.send", new() { ["title"] = "UnitTest", ["content"] = "Quick phone note" }),
            "OnePlus",
            isRemoteRequest: true);
        Assert.True(handoffRes.Success);
        Assert.Contains("Saved handoff note", handoffRes.Message);
    }

    [Fact]
    public async Task RoutineApproval_PausesDependentSteps_AndResumesWithoutRepeatingCompletedWork()
    {
        var hub = new DailyAutomationHub(_secretStore, _database);
        var routine = new RoutineDefinition(
            Id: "approval_resume_test",
            Name: "Approval Resume Test",
            Description: "Tests pause on sensitive step and resume without re-running step 1",
            Trigger: RoutineTriggerKind.Manual,
            ScheduleSpec: null,
            DeviceEventName: null,
            ConditionExpr: null,
            Steps:
            [
                new("Step 1: Battery", "system.battery", new(), IsSensitive: false),
                new("Step 2: Lock", "device.lock", new(), IsSensitive: true),
                new("Step 3: After Lock", "system.status", new(), IsSensitive: false)
            ]);
        hub.SaveRoutine(routine);

        var executedActions = new List<string>();
        Task<(bool Success, string Output)> Executor(RoutineStep s)
        {
            executedActions.Add(s.Action);
            return Task.FromResult((true, $"Executed {s.Action}"));
        }

        // Initial run: executes Step 1, pauses at Step 2, and MUST pause dependent Step 3!
        var pausedReport = await hub.ExecuteRoutineAsync(routine.Id, Executor, dryRun: false, sensitiveApproved: false);
        Assert.Equal("PausedForApproval", pausedReport.Status);
        Assert.Equal(1, pausedReport.PausedAtStepIndex);
        Assert.Single(executedActions);
        Assert.Equal("system.battery", executedActions[0]);
        Assert.Contains("waiting for prior sensitive step approval", pausedReport.StepResults[2].Output);

        // Resume after approval: MUST execute Step 2 and Step 3 WITHOUT repeating Step 1!
        var resumed = await hub.ResumeApprovedRoutineRunAsync(pausedReport.RunId, Executor);
        Assert.Equal("Completed", resumed.Status);
        Assert.Equal(3, executedActions.Count);
        Assert.Equal(["system.battery", "device.lock", "system.status"], executedActions);
    }

    [Fact]
    public async Task ReplyDesk_DraftHandoff_QueuesDeduplicatesAndCancelsCleanly()
    {
        var acl = new AccessControlEngine(_secretStore, _ => true);
        var identity = new DeviceIdentityManager(_secretStore);
        var detector = new HardwareDetector();
        var auto = new DesktopAutomationEngine(acl, _database, detector);
        var loc = new WindowsLocationService(identity.LocalIdentity.DeviceId, identity.LocalIdentity.DeviceName, _database, _secretStore);
        var ai = new LocalAiEngine();
        using var server = new JarvisMeshServer(identity, acl, _database, auto, loc, ai, port: 18445);

        var queued = await server.QueueOrSendDraftToPhoneAsync(
            "oneplus-13", "Office wale Rahul", "+919876543210", "WhatsApp", "Personal",
            "Main 15 minute late ho jaunga", expiryMinutes: 30, explicitDraftId: "draft-rahul-1");
        Assert.Equal("Queued", queued.Status);

        var dup = await server.QueueOrSendDraftToPhoneAsync(
            "oneplus-13", "Office wale Rahul", "+919876543210", "WhatsApp", "Personal",
            "Main 15 minute late ho jaunga", expiryMinutes: 30, explicitDraftId: "draft-rahul-1");
        Assert.Equal("draft-rahul-1", dup.AlertId);
        Assert.Single(server.GetNotificationTimeline());

        Assert.True(server.CancelQueuedNotification("draft-rahul-1"));
        Assert.Equal("Cancelled", server.GetNotificationTimeline().First().Status);
    }

    [Fact]
    public async Task MeshServer_PowerResume_PrunesStaleStateAndPreservesQueuedAlerts()
    {
        var acl = new AccessControlEngine(_secretStore, _ => true);
        var identity = new DeviceIdentityManager(_secretStore);
        var detector = new HardwareDetector();
        var auto = new DesktopAutomationEngine(acl, _database, detector);
        var loc = new WindowsLocationService(identity.LocalIdentity.DeviceId, identity.LocalIdentity.DeviceName, _database, _secretStore);
        var ai = new LocalAiEngine();
        using var server = new JarvisMeshServer(identity, acl, _database, auto, loc, ai, port: 18444);

        var queued = await server.QueueOrSendNotificationAsync("oneplus-13", "Build", "CI Passed", "Build Results", expiryMinutes: 15, explicitAlertId: "alert-wake-1");
        Assert.Equal("Queued", queued.Status);

        await server.HandleWindowsPowerResumeAsync();
        Assert.False(server.IsPeerConnected("oneplus-13"));
        Assert.Equal("Queued", server.GetNotificationTimeline().First(a => a.AlertId == "alert-wake-1").Status);
    }

    [Fact]
    public void AccessControl_MultipleSessions_SelectsValidAndRejectsExpired()
    {
        var acl = new AccessControlEngine(_secretStore, _ => true);
        var oldExpired = new ActiveSession("s-old", "oneplus-13", new byte[32], DateTimeOffset.UtcNow.AddHours(-2), DateTimeOffset.UtcNow.AddMinutes(-5), ConnectionState.ConnectedLocally);
        var fresh = new ActiveSession("s-fresh", "oneplus-13", new byte[32], DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddHours(1), ConnectionState.ConnectedRemotely);
        acl.RegisterSession(oldExpired);
        acl.RegisterSession(fresh);

        Assert.Null(acl.ValidateSession("s-old", "oneplus-13"));
        var valid = acl.ValidateSession("s-fresh", "oneplus-13");
        Assert.NotNull(valid);
        Assert.Equal("s-fresh", valid!.SessionId);
        Assert.Single(acl.GetActiveSessions());
    }

    [Fact]
    public async Task DailyAutomationHub_RoutinesHandoffInboxSearchBackupAndWol_WorkEndToEnd()
    {
        var hub = new DailyAutomationHub(_secretStore, _database);

        // 1. All 6 default templates shipped
        var routines = hub.GetRoutines();
        Assert.Contains(routines, r => r.Id == "start_coding");
        Assert.Contains(routines, r => r.Id == "morning_brief");
        Assert.Contains(routines, r => r.Id == "send_to_laptop");
        Assert.Contains(routines, r => r.Id == "meeting_mode");
        Assert.Contains(routines, r => r.Id == "client_followup");
        Assert.Contains(routines, r => r.Id == "wrap_up");

        // 2. Dry-run & sensitive step approval gate
        var dryReport = await hub.ExecuteRoutineAsync("wrap_up", _ => Task.FromResult((true, "ok")), dryRun: true);
        Assert.True(dryReport.IsDryRun);
        Assert.Equal(3, dryReport.StepResults.Count);

        var gatedReport = await hub.ExecuteRoutineAsync("wrap_up", step => Task.FromResult((true, $"ran {step.Action}")), dryRun: false, sensitiveApproved: false);
        Assert.True(gatedReport.StepResults.Last().RequiresApproval);
        Assert.Contains(hub.GetInboxEntries(), e => e.Kind == "Approval" && e.Status == "PendingApproval");

        // 3. Natural-language routine preview
        var nl = hub.ParseNaturalLanguageRoutinePreview("Every morning open vscode and chrome and check battery");
        Assert.Equal(RoutineTriggerKind.Scheduled, nl.Trigger);
        Assert.True(nl.Steps.Count >= 3);

        // 4. Handoff + Inbox deduplication & cancel
        var h1 = hub.CreateOrUpdateHandoff("tx-1", "file", "Phone -> Laptop", "notes.pdf", "2 chunks", null, 1, 2);
        Assert.Equal("InProgress", h1.Status);
        var h2 = hub.CreateOrUpdateHandoff("tx-1", "file", "Phone -> Laptop", "notes.pdf", "2 chunks", @"C:\Downloads\notes.pdf", 2, 2);
        Assert.Equal("Completed", h2.Status);
        Assert.Single(hub.GetHandoffItems());

        // 5. Document search with source citations + Hinglish voice note -> task
        string docsDir = Path.Combine(_tempDir, "search_docs");
        Directory.CreateDirectory(docsDir);
        File.WriteAllText(Path.Combine(docsDir, "roadmap.md"), "Line 1\nPhase 4 Jarvis Citation Test\nLine 3");
        var hits = hub.SearchDocumentsWithCitations(new Dictionary<string, string> { ["documents"] = docsDir }, "Citation Test");
        Assert.Single(hits);
        Assert.Equal("roadmap.md", hits[0].FileName);
        Assert.Equal(2, hits[0].LineNumber);

        var task = hub.ExtractTaskFromHinglishVoiceNote("Jarvis, kal client ko report bhejna hai");
        Assert.Equal("Hinglish", task.SourceLanguage);
        Assert.Equal("Tomorrow", task.DueHint);

        // 6. Opt-in integrations & Quiet Hours digest
        var gh = hub.SetIntegrationOptIn("GitHub", true);
        Assert.True(gh.IsOptedIn);
        Assert.True(gh.RequiresApprovalToPublish);

        hub.ConfigureQuietHours(true, 0, 23);
        Assert.True(hub.IsCurrentlyQuietHours(new DateTimeOffset(2026, 12, 7, 14, 0, 0, TimeSpan.Zero)));
        string bufMsg = hub.BufferOrDeliverAlertForDigest("Deploy succeeded", new DateTimeOffset(2026, 12, 7, 14, 0, 0, TimeSpan.Zero));
        Assert.Contains("Buffered", bufMsg);
        Assert.Single(hub.FlushQuietHoursDigest());

        // 7. Wake-on-LAN magic packet (6x 0xFF + 16x 6-byte MAC = 102 bytes)
        byte[] wol = DailyAutomationHub.BuildWakeOnLanMagicPacket("AA:BB:CC:DD:EE:FF");
        Assert.Equal(102, wol.Length);
        Assert.Equal(0xFF, wol[0]);
        Assert.Equal(0xAA, wol[6]);

        // 8. AES-256-GCM Encrypted Backup & Restore
        _database.SaveMemory("project_focus", "Jarvis v2.3");
        string backup = hub.ExportEncryptedBackup("MyStrongPass123!");
        Assert.Contains("JARVIS-BACKUP-AES256GCM-V1", backup);
        int restored = hub.ImportEncryptedBackup(backup, "MyStrongPass123!");
        Assert.True(restored >= 6);
    }
}
