using System.Collections.Concurrent;
using System.Text.Json;
using Jarvis.Core.Models;

namespace Jarvis.Core.Security;

/// <summary>
/// Enforces Category A/B/C/D permission policies, explicit confirmation tokens for sensitive actions,
/// device revocation, session expiration, and PERSISTED Emergency Lockdown ("Jarvis, lockdown").
/// </summary>
public sealed class AccessControlEngine
{
    private const string LockdownSecretKey = "jarvis_lockdown_state_v1";
    private const string SettingsSecretKey = "jarvis_acl_settings_v1";

    private readonly DpapiSecretStore? _secretStore;
    private readonly Func<string, bool> _ownerVerifier;

    private readonly ConcurrentDictionary<PermissionCategory, bool> _categoryPermissions = new()
    {
        [PermissionCategory.CategoryA_Basic] = true,
        [PermissionCategory.CategoryB_DeviceOperations] = true,
        [PermissionCategory.CategoryC_PersonalInformation] = true,
        [PermissionCategory.CategoryD_SensitiveActions] = true
    };

    private readonly ConcurrentDictionary<string, (string Action, DateTimeOffset ExpiresAt)> _pendingConfirmations = new();
    private readonly ConcurrentDictionary<string, ActiveSession> _activeSessions = new();

    private static readonly Dictionary<string, PermissionCategory> CommandRegistry = new(StringComparer.OrdinalIgnoreCase)
    {
        // Category A: Basic
        ["system.status"] = PermissionCategory.CategoryA_Basic,
        ["system.battery"] = PermissionCategory.CategoryA_Basic,
        ["system.storage"] = PermissionCategory.CategoryA_Basic,
        ["system.network"] = PermissionCategory.CategoryA_Basic,
        ["system.hardware"] = PermissionCategory.CategoryA_Basic,
        ["ai.chat"] = PermissionCategory.CategoryA_Basic,
        ["ai.vision"] = PermissionCategory.CategoryA_Basic,

        // Category B: Device Operations
        ["app.open"] = PermissionCategory.CategoryB_DeviceOperations,
        ["app.close"] = PermissionCategory.CategoryB_DeviceOperations,
        ["app.switch"] = PermissionCategory.CategoryB_DeviceOperations,
        ["device.lock"] = PermissionCategory.CategoryB_DeviceOperations,
        ["device.unlock"] = PermissionCategory.CategoryB_DeviceOperations,
        ["device.ring"] = PermissionCategory.CategoryB_DeviceOperations,
        ["media.control"] = PermissionCategory.CategoryB_DeviceOperations,
        ["media.volume"] = PermissionCategory.CategoryB_DeviceOperations,
        ["presentation.control"] = PermissionCategory.CategoryB_DeviceOperations,
        ["browser.open_url"] = PermissionCategory.CategoryB_DeviceOperations,
        ["browser.search"] = PermissionCategory.CategoryB_DeviceOperations,
        ["browser.chatgpt"] = PermissionCategory.CategoryB_DeviceOperations,
        ["youtube.play"] = PermissionCategory.CategoryB_DeviceOperations,
        ["maps.route"] = PermissionCategory.CategoryB_DeviceOperations,
        ["calendar.create"] = PermissionCategory.CategoryB_DeviceOperations,
        ["notify.send"] = PermissionCategory.CategoryB_DeviceOperations,
        ["handoff.send"] = PermissionCategory.CategoryB_DeviceOperations,
        ["comm.draft"] = PermissionCategory.CategoryC_PersonalInformation,
        ["workflow.execute"] = PermissionCategory.CategoryB_DeviceOperations,

        // Category C: Personal Information
        ["notify.summaries"] = PermissionCategory.CategoryC_PersonalInformation,
        ["location.get"] = PermissionCategory.CategoryC_PersonalInformation,
        ["location.history"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.list"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.search"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.read"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.summarize"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.create_note"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.open"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.index"] = PermissionCategory.CategoryC_PersonalInformation,
        ["files.download"] = PermissionCategory.CategoryC_PersonalInformation,
        ["screen.capture"] = PermissionCategory.CategoryC_PersonalInformation,

        // Category D: Sensitive Actions
        ["power.logout"] = PermissionCategory.CategoryD_SensitiveActions,
        ["power.restart"] = PermissionCategory.CategoryD_SensitiveActions,
        ["power.shutdown"] = PermissionCategory.CategoryD_SensitiveActions,
        ["files.delete"] = PermissionCategory.CategoryD_SensitiveActions,
        ["security.lockdown"] = PermissionCategory.CategoryD_SensitiveActions,
        ["security.revoke_device"] = PermissionCategory.CategoryD_SensitiveActions
    };

    private sealed record PersistedLockdownState(bool IsActive, string? Reason, DateTimeOffset? ActivatedAtUtc);
    private sealed record PersistedAclSettings(bool CatA, bool CatB, bool CatC, bool CatD, bool AllowScreenshot, bool SpeakResponses);

    public bool IsLockdownActive { get; private set; }
    public string? LockdownReason { get; private set; }
    public bool IsRemoteAccessPaused { get; set; }
    public bool AllowScreenshotCapture { get; set; } = false;
    public bool SpeakResponsesPreference { get; set; } = true;
    public DateTimeOffset? LockdownActivatedAtUtc { get; private set; }
    public string? OwnerUnlockPinHash { get; private set; }

    public event Action<string>? OnLockdownTriggered;
    public event Action? OnAllSessionsRevoked;

    public AccessControlEngine(
        DpapiSecretStore? secretStore = null,
        Func<string, bool>? ownerVerifier = null)
    {
        _secretStore = secretStore;
        _ownerVerifier = ownerVerifier ?? WindowsOwnerAuth.VerifyLocalOwner;
        LoadPersistedState();
    }

    private void LoadPersistedState()
    {
        if (_secretStore is null) return;
        try
        {
            string? lockJson = _secretStore.LoadStringSecret(LockdownSecretKey);
            if (!string.IsNullOrWhiteSpace(lockJson))
            {
                var state = JsonSerializer.Deserialize<PersistedLockdownState>(lockJson);
                if (state is not null && state.IsActive)
                {
                    IsLockdownActive = true;
                    IsRemoteAccessPaused = true;
                    LockdownReason = state.Reason ?? "Persisted Emergency Lockdown";
                    LockdownActivatedAtUtc = state.ActivatedAtUtc;
                }
            }
        }
        catch { }

        try
        {
            string? cfgJson = _secretStore.LoadStringSecret(SettingsSecretKey);
            if (!string.IsNullOrWhiteSpace(cfgJson))
            {
                var cfg = JsonSerializer.Deserialize<PersistedAclSettings>(cfgJson);
                if (cfg is not null)
                {
                    _categoryPermissions[PermissionCategory.CategoryA_Basic] = cfg.CatA;
                    _categoryPermissions[PermissionCategory.CategoryB_DeviceOperations] = cfg.CatB;
                    _categoryPermissions[PermissionCategory.CategoryC_PersonalInformation] = cfg.CatC;
                    _categoryPermissions[PermissionCategory.CategoryD_SensitiveActions] = cfg.CatD;
                    AllowScreenshotCapture = cfg.AllowScreenshot;
                    SpeakResponsesPreference = cfg.SpeakResponses;
                }
            }
        }
        catch { }
    }

    private void PersistLockdownState()
    {
        if (_secretStore is null) return;
        var state = new PersistedLockdownState(IsLockdownActive, LockdownReason, LockdownActivatedAtUtc);
        _secretStore.SaveStringSecret(LockdownSecretKey, JsonSerializer.Serialize(state));
    }

    public void SaveSettings()
    {
        if (_secretStore is null) return;
        var cfg = new PersistedAclSettings(
            CatA: IsCategoryEnabled(PermissionCategory.CategoryA_Basic),
            CatB: IsCategoryEnabled(PermissionCategory.CategoryB_DeviceOperations),
            CatC: IsCategoryEnabled(PermissionCategory.CategoryC_PersonalInformation),
            CatD: IsCategoryEnabled(PermissionCategory.CategoryD_SensitiveActions),
            AllowScreenshot: AllowScreenshotCapture,
            SpeakResponses: SpeakResponsesPreference);
        _secretStore.SaveStringSecret(SettingsSecretKey, JsonSerializer.Serialize(cfg));
    }

    public bool IsKnownCommand(string action) => CommandRegistry.ContainsKey(action);

    public PermissionCategory GetCategory(string action)
    {
        if (!CommandRegistry.TryGetValue(action, out var category))
            throw new UnauthorizedAccessException($"Action '{action}' is not in the JARVIS typed command registry.");
        return category;
    }

    public bool IsCategoryEnabled(PermissionCategory category) =>
        _categoryPermissions.TryGetValue(category, out bool enabled) && enabled;

    public void SetCategoryEnabled(PermissionCategory category, bool enabled)
    {
        _categoryPermissions[category] = enabled;
        SaveSettings();
    }

    public void SetOwnerUnlockPin(string pin)
    {
        if (string.IsNullOrWhiteSpace(pin) || pin.Length < 4)
            throw new ArgumentException("Owner unlock PIN must be at least 4 characters.");
        OwnerUnlockPinHash = CryptoEngine.ComputeSha256Hex(System.Text.Encoding.UTF8.GetBytes($"JARVIS-PIN-V1:{pin}"));
    }

    public void RegisterSession(ActiveSession session)
    {
        if (IsLockdownActive)
            throw new UnauthorizedAccessException("Cannot register a remote session while Emergency Lockdown is active.");
        _activeSessions[session.SessionId] = session;
    }

    public ActiveSession? ValidateSession(string sessionId, string expectedDeviceId)
    {
        if (IsLockdownActive || IsRemoteAccessPaused)
            return null;

        if (!_activeSessions.TryGetValue(sessionId, out var session))
            return null;

        if (session.IsExpired || !string.Equals(session.PeerDeviceId, expectedDeviceId, StringComparison.Ordinal))
        {
            _activeSessions.TryRemove(sessionId, out _);
            return null;
        }

        return session;
    }

    public IReadOnlyCollection<ActiveSession> GetActiveSessions() =>
        _activeSessions.Values.Where(s => !s.IsExpired).ToList();

    public void RevokeSessionsForDevice(string deviceId)
    {
        foreach (var kv in _activeSessions.Where(k => k.Value.PeerDeviceId == deviceId).ToList())
        {
            _activeSessions.TryRemove(kv.Key, out _);
        }
    }

    public void RevokeAllSessions()
    {
        _activeSessions.Clear();
        OnAllSessionsRevoked?.Invoke();
    }

    public (bool Allowed, bool RequiresConfirmation, string? ConfirmationToken, string Reason) AuthorizeCommand(
        CommandRequest request,
        bool isRemoteRequest)
    {
        if (!IsKnownCommand(request.Action))
            return (false, false, null, $"Denied: '{request.Action}' is not an authorized JARVIS command.");

        if (request.Action.Equals("security.lockdown", StringComparison.OrdinalIgnoreCase))
            return (true, false, null, "Emergency lockdown authorized.");

        if (isRemoteRequest && IsLockdownActive)
            return (false, false, null, "Access denied: JARVIS Emergency Lockdown is active. Local owner verification required.");

        if (isRemoteRequest && IsRemoteAccessPaused)
            return (false, false, null, "Access denied: Remote access is currently paused on this Windows device.");

        PermissionCategory category = GetCategory(request.Action);
        if (!IsCategoryEnabled(category))
            return (false, false, null, $"Denied: Permission category '{category}' is disabled by user.");

        if (request.Action.Equals("screen.capture", StringComparison.OrdinalIgnoreCase) && !AllowScreenshotCapture)
            return (false, false, null, "Denied: Screenshot capture requires explicit permission in Security Centre.");

        if (category == PermissionCategory.CategoryD_SensitiveActions)
        {
            if (request.UserConfirmed && !string.IsNullOrWhiteSpace(request.ConfirmationToken))
            {
                if (_pendingConfirmations.TryRemove(request.ConfirmationToken, out var pending)
                    && pending.Action.Equals(request.Action, StringComparison.OrdinalIgnoreCase)
                    && DateTimeOffset.UtcNow <= pending.ExpiresAt)
                {
                    return (true, false, null, "Sensitive action explicitly confirmed.");
                }
                return (false, true, IssueConfirmationToken(request.Action), "Confirmation token invalid or expired. Please confirm again.");
            }

            string token = IssueConfirmationToken(request.Action);
            return (false, true, token, $"Confirmation required for sensitive action '{request.Action}'.");
        }

        return (true, false, null, "Authorized.");
    }

    private string IssueConfirmationToken(string action)
    {
        string token = CryptoEngine.GenerateSecureOneTimeCode(6);
        _pendingConfirmations[token] = (action, DateTimeOffset.UtcNow.AddMinutes(2));
        return token;
    }

    /// <summary>
    /// Emergency command: "Jarvis, lockdown."
    /// Persists across restarts, revokes all sessions, closes live sockets, pauses remote access, preserves local features.
    /// </summary>
    public void TriggerEmergencyLockdown(string reason)
    {
        IsLockdownActive = true;
        IsRemoteAccessPaused = true;
        LockdownReason = reason;
        LockdownActivatedAtUtc = DateTimeOffset.UtcNow;
        _pendingConfirmations.Clear();
        PersistLockdownState();
        RevokeAllSessions();
        OnLockdownTriggered?.Invoke(reason);
    }

    /// <summary>
    /// Restores remote access ONLY after OS-backed local owner verification (Windows Credential UI / PIN).
    /// Paired devices must establish a fresh authenticated session after restore.
    /// </summary>
    public bool RestoreFromLockdown(string? ownerPin = null)
    {
        if (!IsLockdownActive) return true;

        if (!string.IsNullOrEmpty(OwnerUnlockPinHash))
        {
            if (string.IsNullOrWhiteSpace(ownerPin)) return false;
            string suppliedHash = CryptoEngine.ComputeSha256Hex(System.Text.Encoding.UTF8.GetBytes($"JARVIS-PIN-V1:{ownerPin}"));
            if (!string.Equals(suppliedHash, OwnerUnlockPinHash, StringComparison.Ordinal))
                return false;
        }
        else
        {
            bool verified = _ownerVerifier("Verify your Windows account identity to clear JARVIS Emergency Lockdown and allow new remote sessions.");
            if (!verified) return false;
        }

        IsLockdownActive = false;
        IsRemoteAccessPaused = false;
        LockdownReason = null;
        LockdownActivatedAtUtc = null;
        PersistLockdownState();
        return true;
    }
}
