using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Jarvis.Core.Models;
using Jarvis.Core.Security;
using Jarvis.Core.Storage;

namespace Jarvis.Core.Automation;

public enum RoutineTriggerKind { Manual, Scheduled, DeviceEvent }

public sealed record RoutineStep(
    string Label,
    string Action,
    Dictionary<string, string> Parameters,
    bool IsSensitive = false);

public sealed record RoutineDefinition(
    string Id,
    string Name,
    string Description,
    RoutineTriggerKind Trigger,
    string? ScheduleSpec,       // e.g., "09:00"
    string? DeviceEventName,    // e.g., "on_phone_connected", "on_low_battery"
    string? ConditionExpr,      // e.g., "battery>20", "quiet_hours==false"
    List<RoutineStep> Steps,
    bool IsPinned = false);

public sealed record RoutineStepResult(
    int StepIndex,
    string Label,
    string Action,
    bool Success,
    bool RequiresApproval,
    string Output);

public sealed record RoutineRunReport(
    string RoutineId,
    string RoutineName,
    bool IsDryRun,
    DateTimeOffset StartedUtc,
    List<RoutineStepResult> StepResults,
    string RunId = "",
    string Status = "Completed", // Completed, PausedForApproval, Failed
    int? PausedAtStepIndex = null);

public sealed record HandoffItem(
    string TransferId,
    string Kind,            // "link", "file", "screenshot", "note"
    string Direction,       // "Phone -> Laptop", "Laptop -> Phone"
    string Title,
    string PayloadPreview,
    string? LocalPathOrUrl,
    int CompletedChunks,
    int TotalChunks,
    string Status,          // "InProgress", "Completed", "Expired", "Cancelled", "Failed"
    DateTimeOffset CreatedUtc,
    DateTimeOffset ExpiresUtc);

public sealed record InboxEntry(
    string EntryId,
    string Kind,            // "Command", "Transfer", "Failure", "Approval"
    string SourceDevice,
    string Title,
    string Detail,
    string Status,          // "Completed", "PendingApproval", "Failed", "Cancelled", "Queued"
    DateTimeOffset TimestampUtc,
    string? RetryAction = null,
    Dictionary<string, string>? RetryParams = null);

public sealed record IntegrationStatus(
    string Provider,        // "Calendar", "GitHub", "Drive", "GmailDrafts", "HomeAssistant"
    bool IsOptedIn,
    DateTimeOffset? LastSyncUtc,
    string CachedSummary,
    bool RequiresApprovalToPublish = true);

public sealed record QuietHoursDigestConfig(
    bool Enabled,
    int StartHourLocal,     // e.g., 22
    int EndHourLocal,       // e.g., 7
    List<string> BufferedAlerts);

public sealed record DocumentSearchHit(
    string FileName,
    string FolderAlias,
    string FullPath,
    int LineNumber,
    string Snippet);

public sealed record ExtractedTask(
    string Id,
    string Title,
    string SourceLanguage,
    string? DueHint,
    DateTimeOffset CreatedUtc);

/// <summary>
/// Unified Phase 4 daily-use engine:
/// - Routine Builder (6 templates + NL routine preview + scheduled/device-event triggers + dry-run + approval gate)
/// - Handoff Manager (links, files, screenshots, notes with resumable chunk tracking & expiry)
/// - Activity Inbox (commands, transfers, failures, approvals with safe retry/cancel & duplicate prevention)
/// - Local AI & Memory (approved folder/PDF/note search with citations, Hinglish voice notes -> tasks, editable project memory)
/// - Opt-in Live Integrations (Calendar, GitHub, Drive, Gmail drafts, Home Assistant with cached status & approval gate)
/// - Advanced Tools (Notification digests + quiet hours, Uptime/Deployment alerts, Encrypted backup/restore, Wake-on-LAN)
/// </summary>
public sealed class DailyAutomationHub
{
    private const string RoutinesKey = "jarvis_routines_v1";
    private const string RoutineRunsKey = "jarvis_routine_runs_v1";
    private const string IntegrationsKey = "jarvis_integrations_v1";
    private const string QuietHoursKey = "jarvis_quiet_hours_v1";
    private const string FavoritesKey = "jarvis_command_favorites_v1";
    private const string TasksKey = "jarvis_voice_tasks_v1";

    private readonly DpapiSecretStore _secretStore;
    private readonly JarvisDatabase _database;

    private readonly ConcurrentDictionary<string, RoutineDefinition> _routines = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, RoutineRunReport> _routineRuns = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, DateOnly> _lastScheduledRunDay = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, HandoffItem> _handoffs = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, InboxEntry> _inbox = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, IntegrationStatus> _integrations = new(StringComparer.OrdinalIgnoreCase);
    private readonly List<string> _favoriteCommands = new();
    private readonly List<ExtractedTask> _tasks = new();
    private QuietHoursDigestConfig _quietHours = new(false, 22, 7, new());

    public static readonly IReadOnlyList<string> HinglishAutocompleteSuggestions =
    [
        "Jarvis, laptop ki battery kitni hai?",
        "Jarvis, mere laptop par Chrome kholo.",
        "Jarvis, mere laptop par VS Code kholo.",
        "Jarvis, laptop lock kar do.",
        "Jarvis, mera phone kahan hai?",
        "Jarvis, dono devices ka battery status batao.",
        "Jarvis, start coding routine chalao.",
        "Jarvis, morning brief batao.",
        "Jarvis, meeting mode on kar do.",
        "Jarvis, wrap up routine chalao.",
        "Jarvis, next slide karo.",
        "Jarvis, previous slide karo.",
        "Jarvis, laptop storage status batao.",
        "Jarvis, lockdown."
    ];

    public DailyAutomationHub(DpapiSecretStore secretStore, JarvisDatabase database)
    {
        _secretStore = secretStore;
        _database = database;
        SeedDefaultTemplates();
        SeedDefaultIntegrations();
        LoadPersistedState();
    }

    private void SeedDefaultTemplates()
    {
        var defaults = new[]
        {
            new RoutineDefinition(
                "start_coding", "Start Coding", "Opens ChatGPT, Antigravity, VS Code, and WhatsApp.",
                RoutineTriggerKind.Manual, null, null, null,
                [
                    new("Open ChatGPT", "app.open", new() { ["app"] = "chatgpt" }),
                    new("Open Antigravity", "app.open", new() { ["app"] = "antigravity" }),
                    new("Open VS Code", "app.open", new() { ["app"] = "vscode" }),
                    new("Open WhatsApp", "app.open", new() { ["app"] = "whatsapp" })
                ], IsPinned: true),
            new RoutineDefinition(
                "morning_brief", "Morning Brief", "Checks laptop battery, disk space, and network readiness.",
                RoutineTriggerKind.Scheduled, "09:00", null, null,
                [
                    new("Battery Status", "system.battery", new()),
                    new("Storage Status", "system.storage", new()),
                    new("Network Status", "system.network", new())
                ], IsPinned: true),
            new RoutineDefinition(
                "send_to_laptop", "Send to Laptop", "Syncs allowlisted file index and prepares laptop Downloads handoff.",
                RoutineTriggerKind.DeviceEvent, null, "on_phone_connected", null,
                [
                    new("Refresh File Index", "files.index", new()),
                    new("Open Downloads Folder", "app.open", new() { ["app"] = "explorer" })
                ]),
            new RoutineDefinition(
                "meeting_mode", "Meeting Mode", "Mutes laptop media, opens Calendar/Drive, and enables quiet notification digest.",
                RoutineTriggerKind.Manual, null, null, null,
                [
                    new("Mute Volume", "media.volume", new() { ["direction"] = "mute" }),
                    new("Open Calendar", "browser.open_url", new() { ["url"] = "https://calendar.google.com" })
                ]),
            new RoutineDefinition(
                "client_followup", "Client Follow-up", "Creates a structured follow-up note and prepares a Gmail draft (requires approval before sending).",
                RoutineTriggerKind.Manual, null, null, null,
                [
                    new("Create Follow-up Note", "files.create_note", new() { ["fileName"] = "client-followup.md", ["content"] = "# Client Follow-up\n- Action items:\n- Next sync:" }),
                    new("Open Gmail Drafts", "app.open", new() { ["app"] = "gmail" }, IsSensitive: true)
                ]),
            new RoutineDefinition(
                "wrap_up", "Wrap Up", "Reports end-of-day battery/storage and locks Windows (requires approval).",
                RoutineTriggerKind.Scheduled, "20:00", null, null,
                [
                    new("Check Battery", "system.battery", new()),
                    new("Check Storage", "system.storage", new()),
                    new("Lock Windows", "device.lock", new(), IsSensitive: true)
                ], IsPinned: true)
        };

        foreach (var r in defaults) _routines[r.Id] = r;
    }

    private void SeedDefaultIntegrations()
    {
        foreach (string p in new[] { "Calendar", "GitHub", "Drive", "GmailDrafts", "HomeAssistant" })
        {
            _integrations[p] = new IntegrationStatus(p, IsOptedIn: false, LastSyncUtc: null, CachedSummary: "Opt-in disabled (local-only mode).", RequiresApprovalToPublish: true);
        }
    }

    private void LoadPersistedState()
    {
        try
        {
            string? rJson = _secretStore.LoadStringSecret(RoutinesKey);
            if (!string.IsNullOrWhiteSpace(rJson))
            {
                var saved = JsonSerializer.Deserialize<List<RoutineDefinition>>(rJson);
                if (saved is not null)
                    foreach (var r in saved) _routines[r.Id] = r;
            }
        }
        catch { }

        try
        {
            string? iJson = _secretStore.LoadStringSecret(IntegrationsKey);
            if (!string.IsNullOrWhiteSpace(iJson))
            {
                var saved = JsonSerializer.Deserialize<List<IntegrationStatus>>(iJson);
                if (saved is not null)
                    foreach (var i in saved) _integrations[i.Provider] = i;
            }
        }
        catch { }

        try
        {
            string? qJson = _secretStore.LoadStringSecret(QuietHoursKey);
            if (!string.IsNullOrWhiteSpace(qJson))
            {
                var q = JsonSerializer.Deserialize<QuietHoursDigestConfig>(qJson);
                if (q is not null) _quietHours = q;
            }
        }
        catch { }

        try
        {
            string? fJson = _secretStore.LoadStringSecret(FavoritesKey);
            if (!string.IsNullOrWhiteSpace(fJson))
            {
                var favs = JsonSerializer.Deserialize<List<string>>(fJson);
                if (favs is not null) _favoriteCommands.AddRange(favs.Distinct(StringComparer.OrdinalIgnoreCase));
            }
        }
        catch { }

        try
        {
            string? tJson = _secretStore.LoadStringSecret(TasksKey);
            if (!string.IsNullOrWhiteSpace(tJson))
            {
                var savedTasks = JsonSerializer.Deserialize<List<ExtractedTask>>(tJson);
                if (savedTasks is not null) _tasks.AddRange(savedTasks);
            }
        }
        catch { }

        try
        {
            string? runsJson = _secretStore.LoadStringSecret(RoutineRunsKey);
            if (!string.IsNullOrWhiteSpace(runsJson))
            {
                var savedRuns = JsonSerializer.Deserialize<List<RoutineRunReport>>(runsJson);
                if (savedRuns is not null)
                {
                    foreach (var run in savedRuns)
                        if (!string.IsNullOrWhiteSpace(run.RunId)) _routineRuns[run.RunId] = run;
                }
            }
        }
        catch { }
    }

    private void SaveRoutines() =>
        _secretStore.SaveStringSecret(RoutinesKey, JsonSerializer.Serialize(_routines.Values.ToList()));

    private void SaveRoutineRuns() =>
        _secretStore.SaveStringSecret(RoutineRunsKey, JsonSerializer.Serialize(_routineRuns.Values.OrderByDescending(r => r.StartedUtc).Take(30).ToList()));

    private void SaveIntegrations() =>
        _secretStore.SaveStringSecret(IntegrationsKey, JsonSerializer.Serialize(_integrations.Values.ToList()));

    private void SaveQuietHours() =>
        _secretStore.SaveStringSecret(QuietHoursKey, JsonSerializer.Serialize(_quietHours));

    // --- 1. COMMAND BAR: AUTOCOMPLETE & FAVORITES ---

    public IReadOnlyList<string> GetAutocompleteSuggestions(string prefix)
    {
        string q = (prefix ?? "").Trim();
        var pool = _favoriteCommands.Concat(HinglishAutocompleteSuggestions).Distinct(StringComparer.OrdinalIgnoreCase);
        if (string.IsNullOrEmpty(q)) return pool.Take(6).ToList();
        return pool.Where(s => s.Contains(q, StringComparison.OrdinalIgnoreCase)).Take(6).ToList();
    }

    public IReadOnlyList<string> GetFavorites() => _favoriteCommands.ToList();

    public void ToggleFavoriteCommand(string command)
    {
        string trimmed = command.Trim();
        if (string.IsNullOrEmpty(trimmed)) return;
        int idx = _favoriteCommands.FindIndex(x => x.Equals(trimmed, StringComparison.OrdinalIgnoreCase));
        if (idx >= 0) _favoriteCommands.RemoveAt(idx);
        else _favoriteCommands.Insert(0, trimmed);
        _secretStore.SaveStringSecret(FavoritesKey, JsonSerializer.Serialize(_favoriteCommands));
    }

    // --- 2. ROUTINE BUILDER (6 TEMPLATES + NL PREVIEW + DRY-RUN + APPROVAL GATE) ---

    public IReadOnlyList<RoutineDefinition> GetRoutines() =>
        _routines.Values.OrderByDescending(r => r.IsPinned).ThenBy(r => r.Name).ToList();

    public void SaveRoutine(RoutineDefinition routine)
    {
        _routines[routine.Id] = routine;
        SaveRoutines();
    }

    public RoutineDefinition ParseNaturalLanguageRoutinePreview(string naturalLanguagePrompt)
    {
        string p = (naturalLanguagePrompt ?? "").Trim();
        string lower = p.ToLowerInvariant();
        var steps = new List<RoutineStep>();

        if (lower.Contains("vscode") || lower.Contains("code") || lower.Contains("coding"))
            steps.Add(new("Open VS Code", "app.open", new() { ["app"] = "vscode" }));
        if (lower.Contains("chrome"))
            steps.Add(new("Open Chrome", "app.open", new() { ["app"] = "chrome" }));
        if (lower.Contains("github"))
            steps.Add(new("Open GitHub", "app.open", new() { ["app"] = "github" }));
        if (lower.Contains("mute") || lower.Contains("meeting"))
            steps.Add(new("Mute Volume", "media.volume", new() { ["direction"] = "mute" }));
        if (lower.Contains("battery") || lower.Contains("status"))
            steps.Add(new("Check Battery", "system.battery", new()));
        if (lower.Contains("lock"))
            steps.Add(new("Lock Windows", "device.lock", new(), IsSensitive: true));
        if (lower.Contains("note") || lower.Contains("follow"))
            steps.Add(new("Create Note", "files.create_note", new() { ["fileName"] = "routine-note.md", ["content"] = p }));

        if (steps.Count == 0)
            steps.Add(new("System Status", "system.status", new()));

        var trigger = lower.Contains("every") || lower.Contains("subah") || lower.Contains("daily")
            ? RoutineTriggerKind.Scheduled
            : lower.Contains("connect") || lower.Contains("battery")
                ? RoutineTriggerKind.DeviceEvent
                : RoutineTriggerKind.Manual;

        string? schedule = trigger == RoutineTriggerKind.Scheduled ? "09:00" : null;
        string? devEvent = trigger == RoutineTriggerKind.DeviceEvent ? "on_phone_connected" : null;
        string id = $"custom_{Guid.NewGuid().ToString("N")[..6]}";
        string title = p.Length > 36 ? p[..36].Trim() + "..." : (string.IsNullOrWhiteSpace(p) ? "Custom Routine" : p);

        return new RoutineDefinition(id, title, $"Generated preview from: \"{p}\"", trigger, schedule, devEvent, null, steps);
    }

    public IReadOnlyList<RoutineRunReport> GetRoutineRuns() =>
        _routineRuns.Values.OrderByDescending(r => r.StartedUtc).Take(30).ToList();

    public RoutineRunReport? GetRoutineRun(string runId) =>
        _routineRuns.TryGetValue(runId, out var run) ? run : null;

    public async Task<RoutineRunReport> ExecuteRoutineAsync(
        string routineId,
        Func<RoutineStep, Task<(bool Success, string Output)>> executor,
        bool dryRun = false,
        bool sensitiveApproved = false)
    {
        if (!_routines.TryGetValue(routineId, out var routine))
            throw new KeyNotFoundException($"Routine '{routineId}' not found.");

        string runId = $"run-{routine.Id}-{Guid.NewGuid().ToString("N")[..8]}";
        var results = new List<RoutineStepResult>();
        var started = DateTimeOffset.UtcNow;
        string runStatus = "Completed";
        int? pausedIndex = null;

        for (int i = 0; i < routine.Steps.Count; i++)
        {
            var step = routine.Steps[i];
            if (dryRun)
            {
                results.Add(new(i + 1, step.Label, step.Action, true, step.IsSensitive, $"[DRY RUN] Would execute {step.Action} ({string.Join(", ", step.Parameters.Select(kv => $"{kv.Key}={kv.Value}"))})."));
                continue;
            }
            if (step.IsSensitive && !sensitiveApproved)
            {
                string approvalId = $"approval-{runId}-{i}";
                AddOrUpdateInbox(new InboxEntry(
                    approvalId, "Approval", "Windows",
                    $"Approve sensitive step: {step.Label}",
                    $"Routine '{routine.Name}' (run {runId}) paused before '{step.Action}'. Dependent steps paused until approved.",
                    "PendingApproval", DateTimeOffset.UtcNow, step.Action, step.Parameters));
                results.Add(new(i + 1, step.Label, step.Action, false, true, "Paused: explicit approval required before sensitive action."));
                // Pause all remaining dependent steps cleanly instead of running them out of order
                for (int j = i + 1; j < routine.Steps.Count; j++)
                {
                    var dep = routine.Steps[j];
                    results.Add(new(j + 1, dep.Label, dep.Action, false, false, "Paused: waiting for prior sensitive step approval."));
                }
                runStatus = "PausedForApproval";
                pausedIndex = i;
                break;
            }

            var (ok, output) = await executor(step);
            results.Add(new(i + 1, step.Label, step.Action, ok, false, output));
            if (!ok) runStatus = "Failed";
        }

        var report = new RoutineRunReport(routine.Id, routine.Name, dryRun, started, results, runId, runStatus, pausedIndex);
        if (!dryRun)
        {
            _routineRuns[runId] = report;
            SaveRoutineRuns();
        }
        return report;
    }

    /// <summary>
    /// Resumes a paused routine run from the approved step index WITHOUT repeating already-completed prior steps.
    /// </summary>
    public async Task<RoutineRunReport> ResumeApprovedRoutineRunAsync(
        string runId,
        Func<RoutineStep, Task<(bool Success, string Output)>> executor)
    {
        if (!_routineRuns.TryGetValue(runId, out var existing))
            throw new KeyNotFoundException($"Routine run '{runId}' not found.");
        if (existing.Status != "PausedForApproval" || existing.PausedAtStepIndex is null)
            return existing;
        if (!_routines.TryGetValue(existing.RoutineId, out var routine))
            throw new KeyNotFoundException($"Routine '{existing.RoutineId}' not found.");

        int startIdx = existing.PausedAtStepIndex.Value;
        // Preserve already-completed steps strictly before startIdx
        var results = existing.StepResults.Where(r => r.StepIndex - 1 < startIdx).ToList();
        string runStatus = "Completed";
        int? nextPaused = null;

        for (int i = startIdx; i < routine.Steps.Count; i++)
        {
            var step = routine.Steps[i];
            // Only the step being explicitly resumed is pre-approved; any later sensitive step pauses again
            if (step.IsSensitive && i > startIdx)
            {
                string approvalId = $"approval-{runId}-{i}";
                AddOrUpdateInbox(new InboxEntry(
                    approvalId, "Approval", "Windows",
                    $"Approve sensitive step: {step.Label}",
                    $"Routine '{routine.Name}' (run {runId}) paused again before '{step.Action}'.",
                    "PendingApproval", DateTimeOffset.UtcNow, step.Action, step.Parameters));
                results.Add(new(i + 1, step.Label, step.Action, false, true, "Paused: explicit approval required before sensitive action."));
                for (int j = i + 1; j < routine.Steps.Count; j++)
                {
                    var dep = routine.Steps[j];
                    results.Add(new(j + 1, dep.Label, dep.Action, false, false, "Paused: waiting for prior sensitive step approval."));
                }
                runStatus = "PausedForApproval";
                nextPaused = i;
                break;
            }

            var (ok, output) = await executor(step);
            results.Add(new(i + 1, step.Label, step.Action, ok, false, output));
            if (!ok) runStatus = "Failed";
        }

        var updated = existing with { StepResults = results, Status = runStatus, PausedAtStepIndex = nextPaused };
        _routineRuns[runId] = updated;
        SaveRoutineRuns();
        return updated;
    }

    public async Task<List<RoutineRunReport>> FireDeviceEventTriggerAsync(
        string eventName,
        Func<RoutineStep, Task<(bool Success, string Output)>> executor)
    {
        var reports = new List<RoutineRunReport>();
        var matching = _routines.Values
            .Where(r => r.Trigger == RoutineTriggerKind.DeviceEvent &&
                        string.Equals(r.DeviceEventName, eventName, StringComparison.OrdinalIgnoreCase))
            .ToList();
        foreach (var r in matching)
        {
            reports.Add(await ExecuteRoutineAsync(r.Id, executor));
        }
        return reports;
    }

    public async Task<List<RoutineRunReport>> CheckScheduledRoutinesAsync(
        DateTimeOffset localNow,
        Func<RoutineStep, Task<(bool Success, string Output)>> executor)
    {
        var reports = new List<RoutineRunReport>();
        string hhmm = localNow.ToString("HH:mm");
        var today = DateOnly.FromDateTime(localNow.DateTime);
        var due = _routines.Values
            .Where(r => r.Trigger == RoutineTriggerKind.Scheduled &&
                        string.Equals(r.ScheduleSpec, hhmm, StringComparison.Ordinal))
            .ToList();
        foreach (var r in due)
        {
            if (_lastScheduledRunDay.TryGetValue(r.Id, out var lastDay) && lastDay == today) continue;
            _lastScheduledRunDay[r.Id] = today;
            reports.Add(await ExecuteRoutineAsync(r.Id, executor));
        }
        return reports;
    }

    // --- 3. HANDOFF (LINKS, FILES, SCREENSHOTS, NOTES WITH RESUMABLE PROGRESS & EXPIRY) ---

    public HandoffItem CreateOrUpdateHandoff(
        string transferId,
        string kind,
        string direction,
        string title,
        string preview,
        string? localPathOrUrl,
        int completedChunks,
        int totalChunks,
        int expiryMinutes = 60)
    {
        var now = DateTimeOffset.UtcNow;
        bool done = completedChunks >= Math.Max(1, totalChunks);
        var item = new HandoffItem(
            TransferId: transferId,
            Kind: kind,
            Direction: direction,
            Title: title,
            PayloadPreview: preview,
            LocalPathOrUrl: localPathOrUrl,
            CompletedChunks: completedChunks,
            TotalChunks: Math.Max(1, totalChunks),
            Status: done ? "Completed" : "InProgress",
            CreatedUtc: _handoffs.TryGetValue(transferId, out var existing) ? existing.CreatedUtc : now,
            ExpiresUtc: existing is not null ? existing.ExpiresUtc : now.AddMinutes(Math.Clamp(expiryMinutes, 5, 1440)));

        _handoffs[transferId] = item;
        AddOrUpdateInbox(new InboxEntry(
            $"handoff-{transferId}", "Transfer", direction,
            $"Handoff ({kind}): {title}",
            $"{completedChunks}/{item.TotalChunks} chunks • {item.Status}",
            done ? "Completed" : "Queued",
            now));
        return item;
    }

    public IReadOnlyList<HandoffItem> GetHandoffItems()
    {
        var now = DateTimeOffset.UtcNow;
        foreach (var kv in _handoffs)
        {
            if (kv.Value.Status == "InProgress" && now > kv.Value.ExpiresUtc)
                _handoffs[kv.Key] = kv.Value with { Status = "Expired" };
        }
        return _handoffs.Values.OrderByDescending(h => h.CreatedUtc).Take(30).ToList();
    }

    // --- 4. ACTIVITY INBOX (UNIFIED WITH DUPLICATE PREVENTION, RETRY & CANCEL) ---

    public InboxEntry AddOrUpdateInbox(InboxEntry entry)
    {
        _inbox[entry.EntryId] = entry; // Stable EntryId prevents duplicates
        return entry;
    }

    public IReadOnlyList<InboxEntry> GetInboxEntries() =>
        _inbox.Values.OrderByDescending(e => e.TimestampUtc).Take(50).ToList();

    public bool CancelInboxEntry(string entryId)
    {
        if (_inbox.TryGetValue(entryId, out var existing) && existing.Status is "Queued" or "PendingApproval")
        {
            _inbox[entryId] = existing with { Status = "Cancelled", Detail = existing.Detail + " (Cancelled by owner)" };
            return true;
        }
        return false;
    }

    // --- 5. LOCAL AI & MEMORY (FOLDER/PDF/NOTE SEARCH WITH CITATIONS + HINGLISH VOICE NOTES TO TASKS) ---

    public IReadOnlyList<DocumentSearchHit> SearchDocumentsWithCitations(
        IReadOnlyDictionary<string, string> allowedFolders,
        string query,
        int maxHits = 15)
    {
        string q = (query ?? "").Trim();
        if (string.IsNullOrEmpty(q)) return [];

        var hits = new List<DocumentSearchHit>();
        string[] textExts = [".txt", ".md", ".json", ".csv", ".log", ".cs", ".kt", ".py", ".pdf"];

        foreach (var (alias, rootDir) in allowedFolders)
        {
            if (!Directory.Exists(rootDir)) continue;
            IEnumerable<string> files;
            try
            {
                files = Directory.EnumerateFiles(rootDir, "*.*", SearchOption.AllDirectories)
                    .Where(f => textExts.Contains(Path.GetExtension(f), StringComparer.OrdinalIgnoreCase))
                    .Take(200);
            }
            catch { continue; }

            foreach (string file in files)
            {
                if (hits.Count >= maxHits) return hits;
                try
                {
                    var fi = new FileInfo(file);
                    if (fi.Length > 4 * 1024 * 1024) continue;

                    if (fi.Extension.Equals(".pdf", StringComparison.OrdinalIgnoreCase))
                    {
                        // Lightweight printable-ASCII extraction for local PDF text search without external binaries
                        byte[] raw = File.ReadAllBytes(file);
                        string ascii = Encoding.Latin1.GetString(raw);
                        int pos = ascii.IndexOf(q, StringComparison.OrdinalIgnoreCase);
                        if (pos >= 0)
                        {
                            int start = Math.Max(0, pos - 40);
                            int len = Math.Min(120, ascii.Length - start);
                            string snippet = Regex.Replace(ascii.Substring(start, len), @"[^\x20-\x7E]+", " ").Trim();
                            hits.Add(new(fi.Name, alias, file, 1, snippet));
                        }
                    }
                    else
                    {
                        int lineNo = 0;
                        foreach (string line in File.ReadLines(file))
                        {
                            lineNo++;
                            if (line.Contains(q, StringComparison.OrdinalIgnoreCase))
                            {
                                hits.Add(new(fi.Name, alias, file, lineNo, line.Trim().Length > 140 ? line.Trim()[..140] : line.Trim()));
                                break;
                            }
                        }
                    }
                }
                catch { }
            }
        }
        return hits;
    }

    public ExtractedTask ExtractTaskFromHinglishVoiceNote(string voiceNote)
    {
        string raw = (voiceNote ?? "").Trim();
        string lower = raw.ToLowerInvariant();
        string? due = lower.Contains("kal") || lower.Contains("tomorrow") ? "Tomorrow"
            : lower.Contains("aaj") || lower.Contains("today") ? "Today"
            : lower.Contains("shaam") || lower.Contains("evening") ? "This evening"
            : null;

        string cleaned = Regex.Replace(raw, @"^(jarvis|yaad dilana|remind me to|task add karo|note)\s*[:,]?\s*", "", RegexOptions.IgnoreCase).Trim();
        if (string.IsNullOrWhiteSpace(cleaned)) cleaned = raw;
        string lang = Regex.IsMatch(lower, @"\b(kal|aaj|karna|bhejna|yaad|karo|shaam)\b") ? "Hinglish" : "English";

        var task = new ExtractedTask($"task-{Guid.NewGuid().ToString("N")[..8]}", cleaned, lang, due, DateTimeOffset.UtcNow);
        _tasks.Insert(0, task);
        _secretStore.SaveStringSecret(TasksKey, JsonSerializer.Serialize(_tasks.Take(100).ToList()));
        return task;
    }

    public IReadOnlyList<ExtractedTask> GetExtractedTasks() => _tasks.ToList();

    // --- 6. OPT-IN LIVE INTEGRATIONS ---

    public IReadOnlyList<IntegrationStatus> GetIntegrations() => _integrations.Values.OrderBy(i => i.Provider).ToList();

    public IntegrationStatus SetIntegrationOptIn(string provider, bool optedIn, string? cachedSummary = null)
    {
        var updated = new IntegrationStatus(
            Provider: provider,
            IsOptedIn: optedIn,
            LastSyncUtc: optedIn ? DateTimeOffset.UtcNow : null,
            CachedSummary: cachedSummary ?? (optedIn ? $"{provider} synced (cached locally; publish/send requires explicit approval)." : "Opt-in disabled (local-only mode)."),
            RequiresApprovalToPublish: true);
        _integrations[provider] = updated;
        SaveIntegrations();
        return updated;
    }

    // --- 7. ADVANCED TOOLS: QUIET HOURS DIGEST, WAKE-ON-LAN, ENCRYPTED BACKUP & RESTORE ---

    public QuietHoursDigestConfig GetQuietHoursConfig() => _quietHours;

    public void ConfigureQuietHours(bool enabled, int startHourLocal, int endHourLocal)
    {
        _quietHours = _quietHours with
        {
            Enabled = enabled,
            StartHourLocal = Math.Clamp(startHourLocal, 0, 23),
            EndHourLocal = Math.Clamp(endHourLocal, 0, 23)
        };
        SaveQuietHours();
    }

    public bool IsCurrentlyQuietHours(DateTimeOffset? localNow = null)
    {
        if (!_quietHours.Enabled) return false;
        int hour = (localNow ?? DateTimeOffset.Now).Hour;
        return _quietHours.StartHourLocal <= _quietHours.EndHourLocal
            ? hour >= _quietHours.StartHourLocal && hour < _quietHours.EndHourLocal
            : hour >= _quietHours.StartHourLocal || hour < _quietHours.EndHourLocal;
    }

    public string BufferOrDeliverAlertForDigest(string alertSummary, DateTimeOffset? localNow = null)
    {
        if (IsCurrentlyQuietHours(localNow))
        {
            _quietHours.BufferedAlerts.Add($"[{DateTimeOffset.Now:HH:mm}] {alertSummary}");
            SaveQuietHours();
            return $"Buffered for Quiet Hours digest ({_quietHours.BufferedAlerts.Count} pending).";
        }
        return "Deliver immediately (outside Quiet Hours).";
    }

    public IReadOnlyList<string> FlushQuietHoursDigest()
    {
        var items = _quietHours.BufferedAlerts.ToList();
        _quietHours.BufferedAlerts.Clear();
        SaveQuietHours();
        return items;
    }

    public static byte[] BuildWakeOnLanMagicPacket(string macAddress)
    {
        string clean = Regex.Replace(macAddress ?? "", @"[^0-9A-Fa-f]", "");
        if (clean.Length != 12)
            throw new ArgumentException("MAC address must contain 12 hexadecimal characters (e.g., AA:BB:CC:DD:EE:FF).");

        byte[] mac = Convert.FromHexString(clean);
        byte[] packet = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) packet[i] = 0xFF;
        for (int i = 0; i < 16; i++) Buffer.BlockCopy(mac, 0, packet, 6 + i * 6, 6);
        return packet;
    }

    public static async Task<bool> SendWakeOnLanAsync(string macAddress, string broadcastIp = "255.255.255.255", int port = 9)
    {
        byte[] packet = BuildWakeOnLanMagicPacket(macAddress);
        using var udp = new UdpClient { EnableBroadcast = true };
        await udp.SendAsync(packet, packet.Length, broadcastIp, port);
        return true;
    }

    public string ExportEncryptedBackup(string passphrase)
    {
        if (string.IsNullOrWhiteSpace(passphrase) || passphrase.Length < 8)
            throw new ArgumentException("Backup passphrase must be at least 8 characters.");

        var bundle = new
        {
            version = 1,
            exportedAtUtc = DateTimeOffset.UtcNow,
            routines = _routines.Values.ToList(),
            integrations = _integrations.Values.ToList(),
            favorites = _favoriteCommands,
            tasks = _tasks,
            memories = _database.GetAllMemories()
        };
        byte[] plain = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(bundle));
        byte[] salt = RandomNumberGenerator.GetBytes(16);
        byte[] nonce = RandomNumberGenerator.GetBytes(12);
        byte[] key = Rfc2898DeriveBytes.Pbkdf2(passphrase, salt, 100_000, HashAlgorithmName.SHA256, 32);
        byte[] cipher = new byte[plain.Length];
        byte[] tag = new byte[16];
        using (var aes = new AesGcm(key, 16))
        {
            aes.Encrypt(nonce, plain, cipher, tag);
        }
        return JsonSerializer.Serialize(new
        {
            format = "JARVIS-BACKUP-AES256GCM-V1",
            salt = Convert.ToBase64String(salt),
            nonce = Convert.ToBase64String(nonce),
            tag = Convert.ToBase64String(tag),
            ciphertext = Convert.ToBase64String(cipher)
        });
    }

    public int ImportEncryptedBackup(string backupJson, string passphrase)
    {
        using var doc = JsonDocument.Parse(backupJson);
        var root = doc.RootElement;
        byte[] salt = Convert.FromBase64String(root.GetProperty("salt").GetString()!);
        byte[] nonce = Convert.FromBase64String(root.GetProperty("nonce").GetString()!);
        byte[] tag = Convert.FromBase64String(root.GetProperty("tag").GetString()!);
        byte[] cipher = Convert.FromBase64String(root.GetProperty("ciphertext").GetString()!);
        byte[] key = Rfc2898DeriveBytes.Pbkdf2(passphrase, salt, 100_000, HashAlgorithmName.SHA256, 32);
        byte[] plain = new byte[cipher.Length];
        using (var aes = new AesGcm(key, 16))
        {
            aes.Decrypt(nonce, cipher, tag, plain);
        }

        using var bundle = JsonDocument.Parse(plain);
        int restored = 0;
        if (bundle.RootElement.TryGetProperty("routines", out var rArr))
        {
            var list = JsonSerializer.Deserialize<List<RoutineDefinition>>(rArr.GetRawText()) ?? [];
            foreach (var r in list) { _routines[r.Id] = r; restored++; }
            SaveRoutines();
        }
        if (bundle.RootElement.TryGetProperty("memories", out var mObj) && mObj.ValueKind == JsonValueKind.Object)
        {
            foreach (var prop in mObj.EnumerateObject())
            {
                _database.SaveMemory(prop.Name, prop.Value.GetString() ?? "");
                restored++;
            }
        }
        return restored;
    }
}
