using System.Net.Http.Json;
using System.Speech.Synthesis;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Jarvis.Core.Models;

namespace Jarvis.Core.AI;

/// <summary>
/// Local-first AI engine (Ollama default) + Hindi/English/Hinglish device-aware command router
/// + Windows SAPI local TTS. Cloud AI (OpenAI/Gemini) is disabled by default and requires explicit user opt-in.
/// </summary>
public sealed class LocalAiEngine
{
    private readonly HttpClient _http = new() { Timeout = TimeSpan.FromSeconds(120) };
    private readonly SpeechSynthesizer _tts = new();

    public string OllamaEndpoint { get; set; } = "http://127.0.0.1:11434";
    public string ActiveLocalModel { get; set; } = "llama3.2:3b";
    public string ActiveVisionModel { get; set; } = "moondream";
    public bool CloudAiEnabled { get; set; } = false;
    public bool SpeakResponses { get; set; } = true;

    public LocalAiEngine()
    {
        try
        {
            _tts.SetOutputToDefaultAudioDevice();
            _tts.Rate = 0;
        }
        catch { }
    }

    /// <summary>
    /// Parses Hindi, English, and Hinglish natural voice/text commands into typed, device-aware intents.
    /// Never generates arbitrary shell commands.
    /// </summary>
    public RoutedIntent RouteCommand(string rawInput)
    {
        string text = rawInput.Trim();
        string lower = text.ToLowerInvariant();
        string lang = DetectLanguage(lower);

        // Strip wake word ("hey jarvis", "jarvis")
        lower = Regex.Replace(lower, @"^(hey\s+)?jarvis[,\s:]*", "", RegexOptions.IgnoreCase).Trim();

        // 1. Emergency Lockdown (highest priority)
        if (lower.Contains("lockdown") || lower.Contains("lock down") || lower.Contains("emergency stop"))
        {
            return new RoutedIntent(
                Target: TargetDevice.Both,
                Action: "security.lockdown",
                Parameters: new(),
                Category: PermissionCategory.CategoryD_SensitiveActions,
                IsEmergencyLockdown: true,
                OriginalText: text,
                DetectedLanguage: lang);
        }

        // Determine target device from context
        bool mentionsPhone = lower.Contains("phone") || lower.Contains("oneplus") || lower.Contains("mobile");
        bool mentionsLaptop = lower.Contains("laptop") || lower.Contains("pc") || lower.Contains("computer") || lower.Contains("windows");
        bool mentionsBoth = lower.Contains("dono") || lower.Contains("both") || (mentionsPhone && mentionsLaptop);

        TargetDevice target = mentionsBoth
            ? TargetDevice.Both
            : mentionsPhone && !mentionsLaptop
                ? TargetDevice.Android
                : TargetDevice.Windows;

        // 2. Location / Find My Device
        if (lower.Contains("kahan hai") || lower.Contains("where is") || lower.Contains("location") || lower.Contains("locate") || lower.Contains("find my"))
        {
            // "phone ki location laptop par dikhao" or "mera phone kahan hai?" -> query Android location
            TargetDevice locTarget = mentionsPhone ? TargetDevice.Android : (mentionsLaptop ? TargetDevice.Windows : TargetDevice.Both);
            return new RoutedIntent(locTarget, "location.get", new(), PermissionCategory.CategoryC_PersonalInformation, false, text, lang);
        }

        // 3. Ring device
        if (lower.Contains("ring") || lower.Contains("bajao") || lower.Contains("alarm"))
        {
            return new RoutedIntent(target, "device.ring", new(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }

        // 4. Battery
        if (lower.Contains("battery") || lower.Contains("charge"))
        {
            return new RoutedIntent(target, "system.battery", new(), PermissionCategory.CategoryA_Basic, false, text, lang);
        }

        // 5. Unlock / Lock device (word-boundary check so "block my calendar" never triggers lock)
        if (Regex.IsMatch(lower, @"\bunlock\b"))
        {
            return new RoutedIntent(target, "device.unlock", new(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }
        if (Regex.IsMatch(lower, @"\block\b"))
        {
            return new RoutedIntent(target, "device.lock", new(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }

        // 6. Power actions (Category D - confirmation enforced)
        if (lower.Contains("shutdown") || lower.Contains("shut down") || lower.Contains("band kar"))
        {
            return new RoutedIntent(TargetDevice.Windows, "power.shutdown", new(), PermissionCategory.CategoryD_SensitiveActions, false, text, lang);
        }
        if (lower.Contains("restart") || lower.Contains("reboot"))
        {
            return new RoutedIntent(TargetDevice.Windows, "power.restart", new(), PermissionCategory.CategoryD_SensitiveActions, false, text, lang);
        }
        if (lower.Contains("log out") || lower.Contains("logout") || lower.Contains("sign out"))
        {
            return new RoutedIntent(TargetDevice.Windows, "power.logout", new(), PermissionCategory.CategoryD_SensitiveActions, false, text, lang);
        }

        // 7. Screenshot
        if (lower.Contains("screenshot") || lower.Contains("screen shot"))
        {
            return new RoutedIntent(TargetDevice.Windows, "screen.capture", new(), PermissionCategory.CategoryC_PersonalInformation, false, text, lang);
        }

        // 8. Notifications on phone
        if (lower.Contains("notification"))
        {
            return new RoutedIntent(TargetDevice.Android, "notify.summaries", new(), PermissionCategory.CategoryC_PersonalInformation, false, text, lang);
        }

        // 9. Latest PDF in Downloads
        if (lower.Contains("latest pdf") || (lower.Contains("downloads") && lower.Contains("pdf")))
        {
            return new RoutedIntent(
                TargetDevice.Windows,
                "files.open",
                new() { ["folder"] = "downloads", ["file"] = "latest_pdf" },
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang);
        }

        // 10. Create document / note
        if ((lower.Contains("document") || lower.Contains("note")) && (lower.Contains("create") || lower.Contains("banao") || lower.Contains("likho")))
        {
            return new RoutedIntent(
                TargetDevice.Windows,
                "files.create_note",
                new() { ["title"] = $"Jarvis_Note_{DateTime.Now:HHmmss}", ["content"] = text },
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang);
        }

        // 10.5. Delete allowlisted file or folder (Category D - ALWAYS requires explicit confirmation)
        if ((lower.Contains("delete") || lower.Contains("hata do") || lower.Contains("remove")) &&
            (lower.Contains("file") || lower.Contains("folder") || lower.Contains("document") || lower.Contains("pdf") || lower.Contains("note") || mentionsLaptop))
        {
            string targetName = Regex.Replace(
                text,
                @"(?i)(hey\s+)?jarvis|\b(delete|remove|hata\s*do|hatao|kar\s*do|kr\s*do|karo|kro|krde|karde|file|folder|laptop|computer|pc|windows|se|me|mein|m|par|pe|mere|mera|ye|ko|from|my|the|on)\b",
                " ");
            targetName = Regex.Replace(targetName, @"\s+", " ").Trim(',', '.', ':');
            if (!string.IsNullOrWhiteSpace(targetName))
            {
                return new RoutedIntent(
                    TargetDevice.Windows,
                    "files.delete",
                    new() { ["folder"] = "all", ["file"] = targetName },
                    PermissionCategory.CategoryD_SensitiveActions,
                    false, text, lang);
            }
        }

        // 10.6. Find / Search folder or file across allowlisted directories
        if ((lower.Contains("dhundh") || lower.Contains("dhund") || lower.Contains("find ") || lower.Contains("search ")) &&
            (lower.Contains("folder") || lower.Contains("file") || lower.Contains("pdf") || lower.Contains("document") || lower.Contains("documents") || lower.Contains("downloads") || lower.Contains("desktop")))
        {
            string q = Regex.Replace(
                text,
                @"(?i)(hey\s+)?jarvis|\b(dhundh|dhund|find|search|kar\s*do|kr\s*do|kar\s*ke|krke|karo|kro|do|de|folder|file|laptop|computer|pc|windows|phone|mobile|se|me|mein|m|par|pe|mere|mera|ye|ko|in|from|my|the|on)\b",
                " ");
            q = Regex.Replace(q, @"\s+", " ").Trim(',', '.', ':');
            return new RoutedIntent(
                TargetDevice.Windows,
                "files.search",
                new() { ["folder"] = "all", ["query"] = q },
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang);
        }

        // 10.7. Open allowlisted folder or file by name
        if ((lower.Contains("folder") || lower.Contains("file")) &&
            (lower.Contains("open") || lower.Contains("khol") || lower.Contains("dikhao")))
        {
            string targetName = Regex.Replace(
                text,
                @"(?i)(hey\s+)?jarvis|\b(open|kholo|khol|dikhao|kar\s*do|kr\s*do|karo|kro|krde|karde|folder|file|laptop|computer|pc|windows|se|me|mein|m|par|pe|mere|mera|ye|ko|in|from|my|the|on)\b",
                " ");
            targetName = Regex.Replace(targetName, @"\s+", " ").Trim(',', '.', ':');
            if (!string.IsNullOrWhiteSpace(targetName))
            {
                return new RoutedIntent(
                    TargetDevice.Windows,
                    "files.open",
                    new() { ["folder"] = "all", ["file"] = targetName },
                    PermissionCategory.CategoryC_PersonalInformation,
                    false, text, lang);
            }
        }

        // 11. Summarize file
        if (lower.Contains("summary") || lower.Contains("summarize") || lower.Contains("summarise"))
        {
            return new RoutedIntent(
                TargetDevice.Windows,
                "files.list",
                new() { ["folder"] = "documents" },
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang);
        }

        // 11.5. ChatGPT with prompt ("chatgpt open krke uske andr ... likh do")
        if (lower.Contains("chatgpt") || lower.Contains("chat gpt"))
        {
            string extracted = Regex.Replace(
                text,
                @"(?i)(hey\s+)?jarvis|chat\s*gpt|open\s*(karke|krke|karo|kro|kar|kr)?|kholo|khol\s*ke|uske\s*(andar|andr|mein|me)|likh\s*(dena|do|de)?|type\s*(karo|kro|kar|kr)?|pucho|\bask\b|on\s*(my\s*)?laptop",
                " ").Trim();
            extracted = Regex.Replace(extracted, @"\s+", " ").Trim(',', '.', ':');
            return new RoutedIntent(
                TargetDevice.Windows,
                "browser.chatgpt",
                new() { ["prompt"] = extracted },
                PermissionCategory.CategoryB_DeviceOperations,
                false, text, lang);
        }

        // 11.6. Play song / video on YouTube (laptop or phone)
        if ((lower.StartsWith("play ") || lower.Contains("song") || lower.Contains("bajao")) && !lower.Contains("play music") && !lower.Contains("play_pause"))
        {
            string query = Regex.Replace(text, @"(?i)(hey\s+)?jarvis|\bplay\b|on\s*youtube|youtube\s*(par|pe)?|bajao|song|gaana|gana|chalao|on\s*(my\s*)?phone|on\s*(my\s*)?laptop|phone\s*(par|pe)", " ");
            query = Regex.Replace(query, @"\s+", " ").Trim();
            if (!string.IsNullOrWhiteSpace(query))
                return new RoutedIntent(mentionsPhone && !mentionsLaptop ? TargetDevice.Android : TargetDevice.Windows, "youtube.play", new() { ["query"] = query }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }

        // 11.65. Phone Call / Answer / Decline / Message from Windows -> Phone
        if (lower.Contains("answer call") || lower.Contains("answer this") || lower.Contains("call utha"))
            return new RoutedIntent(TargetDevice.Android, "call.answer", new(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        if (lower.Contains("decline call") || lower.Contains("reject call") || lower.Contains("cut call") || lower.Contains("call kaat"))
            return new RoutedIntent(TargetDevice.Android, "call.decline", new(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang);

        var callMatch = Regex.Match(lower, @"(?:call|dial)\s+(.+)");
        if (callMatch.Success && !lower.Contains("answer") && !lower.Contains("decline"))
        {
            string who = Regex.Replace(callMatch.Groups[1].Value, @"\b(on|my|phone|mobile|karo|krdo|kro|ko)\b", "").Trim();
            if (!string.IsNullOrWhiteSpace(who))
                return new RoutedIntent(TargetDevice.Android, "call.place", new() { ["target"] = who }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }

        // 11.7. Route / Directions
        if (lower.Contains("route") || lower.Contains("directions") || lower.Contains("navigate to") || lower.Contains("rasta"))
        {
            string dest = Regex.Replace(text, @"(?i)(hey\s+)?jarvis|tell\s*me\s*(the\s*)?|route\s*(for|to)?|directions\s*(for|to)?|navigate\s*to|from\s*my\s*location|ka\s*rasta\s*batao|rasta", " ");
            dest = Regex.Replace(dest, @"\s+", " ").Trim();
            if (!string.IsNullOrWhiteSpace(dest))
                return new RoutedIntent(TargetDevice.Windows, "maps.route", new() { ["destination"] = dest }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }

        // 11.8. Calendar block
        if (lower.Contains("calendar") && (lower.Contains("block") || lower.Contains("add") || lower.Contains("schedule") || lower.Contains("event")))
        {
            string title = Regex.Replace(text, @"(?i)(hey\s+)?jarvis|block\s*(my\s*)?calendar\s*(for|on)?|schedule|add\s*to\s*calendar|calendar", " ");
            title = Regex.Replace(title, @"\s+", " ").Trim();
            return new RoutedIntent(TargetDevice.Windows, "calendar.create", new() { ["title"] = string.IsNullOrWhiteSpace(title) ? "Blocked Time" : title }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }

        // 12. Open allowlisted apps (Windows + Web + Android phone apps)
        string[] appNames =
        [
            "chrome", "edge", "notepad", "calculator", "explorer", "vscode", "antigravity", "spotify", "settings", "taskmanager",
            "whatsapp", "gmail", "youtube", "github", "drive", "instagram", "maps", "linkedin", "telegram", "camera", "messages"
        ];
        foreach (string app in appNames)
        {
            if (lower.Contains(app) && (lower.Contains("open") || lower.Contains("khol") || lower.Contains("start") || lower.Contains("launch") || lower.Contains("chala")))
            {
                TargetDevice appTarget = mentionsPhone && !mentionsLaptop
                    ? TargetDevice.Android
                    : TargetDevice.Windows;
                return new RoutedIntent(
                    appTarget,
                    "app.open",
                    new() { ["app"] = app },
                    PermissionCategory.CategoryB_DeviceOperations,
                    false, text, lang);
            }
            if (lower.Contains(app) && (lower.Contains("close") || lower.Contains("band")))
            {
                return new RoutedIntent(
                    TargetDevice.Windows,
                    "app.close",
                    new() { ["app"] = app },
                    PermissionCategory.CategoryB_DeviceOperations,
                    false, text, lang);
            }
        }

        // 13. Volume / Media
        if (lower.Contains("mute"))
            return new RoutedIntent(TargetDevice.Windows, "media.volume", new() { ["operation"] = "mute" }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        if (lower.Contains("volume up") || lower.Contains("awaz badhao") || lower.Contains("increase volume"))
            return new RoutedIntent(TargetDevice.Windows, "media.volume", new() { ["operation"] = "up", ["steps"] = "5" }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        if (lower.Contains("volume down") || lower.Contains("awaz kam") || lower.Contains("decrease volume"))
            return new RoutedIntent(TargetDevice.Windows, "media.volume", new() { ["operation"] = "down", ["steps"] = "5" }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        if (lower.Contains("pause") || lower.Contains("play music"))
            return new RoutedIntent(TargetDevice.Windows, "media.control", new() { ["operation"] = "play_pause" }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);

        // 14. System / Storage / Network status
        if (lower.Contains("storage") || lower.Contains("disk"))
            return new RoutedIntent(TargetDevice.Windows, "system.storage", new(), PermissionCategory.CategoryA_Basic, false, text, lang);
        if (lower.Contains("status") || lower.Contains("health"))
            return new RoutedIntent(target, "system.status", new(), PermissionCategory.CategoryA_Basic, false, text, lang);

        // 15. Web search
        if (lower.StartsWith("search ") || lower.Contains("google ") || lower.Contains("search karo"))
        {
            string query = Regex.Replace(lower, @"\b(search|google|karo|for|internet|par)\b", "", RegexOptions.IgnoreCase).Trim();
            return new RoutedIntent(TargetDevice.Windows, "browser.search", new() { ["query"] = string.IsNullOrWhiteSpace(query) ? text : query }, PermissionCategory.CategoryB_DeviceOperations, false, text, lang);
        }

        // Default: Local AI conversation
        return new RoutedIntent(
            Target: TargetDevice.Windows,
            Action: "ai.chat",
            Parameters: new() { ["prompt"] = text },
            Category: PermissionCategory.CategoryA_Basic,
            IsEmergencyLockdown: false,
            OriginalText: text,
            DetectedLanguage: lang);
    }

    public async Task<bool> IsOllamaAvailableAsync(CancellationToken ct = default)
    {
        try
        {
            using var res = await _http.GetAsync($"{OllamaEndpoint.TrimEnd('/')}/api/tags", ct);
            return res.IsSuccessStatusCode;
        }
        catch
        {
            return false;
        }
    }

    public async Task<List<string>> ListLocalOllamaModelsAsync(CancellationToken ct = default)
    {
        var models = new List<string>();
        try
        {
            using var res = await _http.GetAsync($"{OllamaEndpoint.TrimEnd('/')}/api/tags", ct);
            if (!res.IsSuccessStatusCode) return models;
            using var doc = JsonDocument.Parse(await res.Content.ReadAsStringAsync(ct));
            if (doc.RootElement.TryGetProperty("models", out var arr))
            {
                foreach (var item in arr.EnumerateArray())
                {
                    string? name = item.GetProperty("name").GetString();
                    if (!string.IsNullOrWhiteSpace(name)) models.Add(name);
                }
            }
        }
        catch { }
        return models;
    }

    public async Task<string> GenerateLocalResponseAsync(string prompt, CancellationToken ct = default)
    {
        try
        {
            var payload = new
            {
                model = ActiveLocalModel,
                prompt = $"You are JARVIS, a private, honest, concise personal AI assistant supporting English, Hindi, and Hinglish. CRITICAL RULE: You are in chat-only mode right now — NEVER lie or pretend that you opened an app, unlocked a device, or ran a system action. If the user asked for a device action that was not executed, honestly tell them which exact JARVIS command to use.\nUser: {prompt}\nJARVIS:",
                stream = false
            };

            using var res = await _http.PostAsJsonAsync($"{OllamaEndpoint.TrimEnd('/')}/api/generate", payload, ct);
            if (res.IsSuccessStatusCode)
            {
                using var doc = JsonDocument.Parse(await res.Content.ReadAsStringAsync(ct));
                if (doc.RootElement.TryGetProperty("response", out var respProp))
                {
                    return respProp.GetString()?.Trim() ?? "I processed your request locally.";
                }
            }
        }
        catch
        {
            // Fall through to honest offline local response
        }

        return $"Local Ollama runtime is not currently running on {OllamaEndpoint} (recommended model: {ActiveLocalModel}). " +
               "Install/start Ollama to enable full offline LLM chat; all JARVIS device control, location, and security commands continue working locally.";
    }

    /// <summary>
    /// Analyzes an image locally using an installed Ollama multimodal vision model (e.g., moondream, llava, llama3.2-vision).
    /// Zero cloud upload — image bytes stay strictly on the user's own laptop.
    /// </summary>
    public async Task<string> AnalyzeImageAsync(string prompt, string imageBase64, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(imageBase64))
            return "No image data was provided for analysis.";

        // Strip optional data URI prefix (e.g., "data:image/jpeg;base64,")
        string cleanBase64 = imageBase64.Contains(',')
            ? imageBase64[(imageBase64.IndexOf(',') + 1)..].Trim()
            : imageBase64.Trim();

        string question = string.IsNullOrWhiteSpace(prompt)
            ? "Describe what is in this image clearly and concisely."
            : prompt.Trim();

        try
        {
            var installed = await ListLocalOllamaModelsAsync(ct);
            if (installed.Count == 0)
            {
                return $"Local Ollama runtime is not reachable on {OllamaEndpoint}. Start Ollama and pull a vision model (ollama pull {ActiveVisionModel}) to analyze photos privately.";
            }

            string? visionModel = installed.FirstOrDefault(m => m.StartsWith(ActiveVisionModel, StringComparison.OrdinalIgnoreCase))
                ?? installed.FirstOrDefault(m =>
                    m.Contains("vision", StringComparison.OrdinalIgnoreCase) ||
                    m.Contains("llava", StringComparison.OrdinalIgnoreCase) ||
                    m.Contains("moondream", StringComparison.OrdinalIgnoreCase) ||
                    m.Contains("minicpm-v", StringComparison.OrdinalIgnoreCase) ||
                    m.Contains("bakllava", StringComparison.OrdinalIgnoreCase));

            if (visionModel is null)
            {
                return $"No local vision model is installed in Ollama yet (installed: {string.Join(", ", installed)}). " +
                       $"Run 'ollama pull {ActiveVisionModel}' on your laptop to enable private offline photo analysis.";
            }

            var payload = new
            {
                model = visionModel,
                prompt = $"You are JARVIS, a private, honest visual assistant. Answer the user's question accurately based ONLY on what is visibly present in this image. If something is unclear, say so honestly.\nUser question: {question}",
                images = new[] { cleanBase64 },
                stream = false
            };

            using var res = await _http.PostAsJsonAsync($"{OllamaEndpoint.TrimEnd('/')}/api/generate", payload, ct);
            if (res.IsSuccessStatusCode)
            {
                using var doc = JsonDocument.Parse(await res.Content.ReadAsStringAsync(ct));
                if (doc.RootElement.TryGetProperty("response", out var respProp))
                {
                    string answer = respProp.GetString()?.Trim() ?? "";
                    if (!string.IsNullOrWhiteSpace(answer))
                        return $"[{visionModel}] {answer}";
                }
            }
            else
            {
                string err = await res.Content.ReadAsStringAsync(ct);
                return $"Local vision model '{visionModel}' returned HTTP {(int)res.StatusCode}: {err}";
            }
        }
        catch (TaskCanceledException)
        {
            return "Local vision analysis timed out while waiting for Ollama. Try a smaller image or try again once the model is loaded in RAM.";
        }
        catch (Exception ex)
        {
            return $"Local vision analysis failed: {ex.Message}";
        }

        return "Local vision model did not return a description.";
    }

    public void SpeakAsync(string text)
    {
        if (!SpeakResponses || string.IsNullOrWhiteSpace(text)) return;
        try
        {
            _tts.SpeakAsyncCancelAll();
            _tts.SpeakAsync(text);
        }
        catch { }
    }

    private static string DetectLanguage(string lower)
    {
        string[] hinglishMarkers = ["kholo", "kar do", "kitni", "kahan", "mera", "mere", "dono", "batao", "bhejo", "dikhao", "band", "awaz", "banao"];
        if (hinglishMarkers.Any(m => lower.Contains(m))) return "Hinglish";
        if (lower.Any(c => c >= 0x0900 && c <= 0x097F)) return "Hindi";
        return "English";
    }
}
