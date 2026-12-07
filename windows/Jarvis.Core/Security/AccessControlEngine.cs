using System.Collections.Concurrent;
using Jarvis.Core.Models;

namespace Jarvis.Core.Security;

/// <summary>
/// Enforces Category A/B/C/D permission policies, explicit confirmation tokens for sensitive actions,
/// device revocation, session expiration, and Emergency Lockdown ("Jarvis, lockdown").
/// </summary>
public sealed class AccessControlEngine
{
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

        // Category B: Device Operations
        ["app.open"] = PermissionCategory.CategoryB_DeviceOperations,
        ["app.close"] = PermissionCategory.CategoryB_DeviceOperations,
        ["app.switch"] = PermissionCategory.CategoryB_DeviceOperations,
        ["device.lock"] = PermissionCategory.CategoryB_DeviceOperations,
        ["device.ring"] = PermissionCategory.CategoryB_DeviceOperations,
        ["media.control"] = PermissionCategory.CategoryB_DeviceOperations,
        ["media.volume"] = PermissionCategory.CategoryB_DeviceOperations,
        ["browser.open_url"] = PermissionCategory.CategoryB_DeviceOperations,
        ["browser.search"] = PermissionCategory.CategoryB_DeviceOperations,
        ["browser.chatgpt"] = PermissionCategory.CategoryB_DeviceOperations,
        ["device.unlock"] = PermissionCategory.CategoryB_DeviceOperations,
        ["notify.send"] = PermissionCategory.CategoryB_DeviceOperations,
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
        ["security.lockdown"] = PermissionCategory.CategoryD_SensitiveActions,
        ["security.revoke_device"] = PermissionCategory.CategoryD_SensitiveActions
    };

    public bool IsLockdownActive { get; private set; }
    public bool IsRemoteAccessPaused { get; set; }
    public bool AllowScreenshotCapture { get; set; } = false; // Explicit opt-in required
    public DateTimeOffset? LockdownActivatedAtUtc { get; private set; }
    public string? OwnerUnlockPinHash { get; private set; }

    public event Action<string>? OnLockdownTriggered;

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
    }

    public void SetOwnerUnlockPin(string pin)
    {
        if (string.IsNullOrWhiteSpace(pin) || pin.Length < 4)
            throw new ArgumentException("Owner unlock PIN must be at least 4 characters.");
        OwnerUnlockPinHash = CryptoEngine.ComputeSha256Hex(System.Text.Encoding.UTF8.GetBytes($"JARVIS-PIN-V1:{pin}"));
    }

    public void RegisterSession(ActiveSession session)
    {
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
    }

    /// <summary>
    /// Evaluates whether a command may proceed right now.
    /// </summary>
    public (bool Allowed, bool RequiresConfirmation, string? ConfirmationToken, string Reason) AuthorizeCommand(
        CommandRequest request,
        bool isRemoteRequest)
    {
        if (!IsKnownCommand(request.Action))
            return (false, false, null, $"Denied: '{request.Action}' is not an authorized JARVIS command.");

        // Emergency lockdown is always permitted
        if (request.Action.Equals("security.lockdown", StringComparison.OrdinalIgnoreCase))
            return (true, false, null, "Emergency lockdown authorized.");

        if (isRemoteRequest && IsLockdownActive)
            return (false, false, null, "Access denied: JARVIS Emergency Lockdown is active. Owner re-authentication required.");

        if (isRemoteRequest && IsRemoteAccessPaused)
            return (false, false, null, "Access denied: Remote access is currently paused on this Windows device.");

        PermissionCategory category = GetCategory(request.Action);
        if (!IsCategoryEnabled(category))
            return (false, false, null, $"Denied: Permission category '{category}' is disabled by user.");

        if (request.Action.Equals("screen.capture", StringComparison.OrdinalIgnoreCase) && !AllowScreenshotCapture)
            return (false, false, null, "Denied: Screenshot capture requires explicit permission to be enabled in Security Centre.");

        // Category D always requires explicit confirmation with a short-lived token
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
    /// Stops pending automation, revokes active sessions, pauses remote control, preserves local functionality.
    /// </summary>
    public void TriggerEmergencyLockdown(string reason)
    {
        IsLockdownActive = true;
        IsRemoteAccessPaused = true;
        LockdownActivatedAtUtc = DateTimeOffset.UtcNow;
        _pendingConfirmations.Clear();
        RevokeAllSessions();
        OnLockdownTriggered?.Invoke(reason);
    }

    public bool RestoreFromLockdown(string? ownerPin)
    {
        if (!IsLockdownActive) return true;

        if (!string.IsNullOrEmpty(OwnerUnlockPinHash))
        {
            if (string.IsNullOrWhiteSpace(ownerPin)) return false;
            string suppliedHash = CryptoEngine.ComputeSha256Hex(System.Text.Encoding.UTF8.GetBytes($"JARVIS-PIN-V1:{ownerPin}"));
            if (!string.Equals(suppliedHash, OwnerUnlockPinHash, StringComparison.Ordinal))
                return false;
        }

        IsLockdownActive = false;
        IsRemoteAccessPaused = false;
        LockdownActivatedAtUtc = null;
        return true;
    }
}
