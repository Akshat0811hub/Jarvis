package com.jarvis.ecosystem.ai

import com.jarvis.ecosystem.model.PermissionCategory
import com.jarvis.ecosystem.model.RoutedIntent
import com.jarvis.ecosystem.model.TargetDevice

/**
 * Device-aware Hindi, English, and Hinglish AI Agent command router.
 * Maps natural instructions strictly to real executable typed commands — never lies or pretends.
 */
object HinglishCommandRouter {

    fun route(rawInput: String): RoutedIntent {
        val text = rawInput.trim()
        val lower = text.lowercase()
            .replace(Regex("^(hello\\s+|hey\\s+|ok\\s+)?(one\\s*plus|1\\+|jarvis)[,\\s:]*"), "")
            .trim()

        val lang = detectLanguage(lower)

        if (lower.contains("lockdown") || lower.contains("lock down") || lower.contains("emergency stop")) {
            return RoutedIntent(
                target = TargetDevice.Both,
                action = "security.lockdown",
                parameters = emptyMap(),
                category = PermissionCategory.CategoryD_SensitiveActions,
                isEmergencyLockdown = true,
                originalText = text,
                detectedLanguage = lang
            )
        }

        val mentionsPhone = lower.contains("phone") || lower.contains("oneplus") || lower.contains("mobile")
        val mentionsLaptop = lower.contains("laptop") || lower.contains("pc") || lower.contains("windows") || lower.contains("computer")
        val mentionsBoth = lower.contains("dono") || lower.contains("both") || (mentionsPhone && mentionsLaptop)
        val deviceExplicitlySpecified = mentionsPhone || mentionsLaptop || mentionsBoth

        val target = when {
            mentionsBoth -> TargetDevice.Both
            mentionsPhone && !mentionsLaptop -> TargetDevice.Android
            else -> TargetDevice.Windows
        }

        // Natural Hinglish voice-to-draft: "Office wale Rahul ko bol do main 15 minute late ho jaunga"
        val hinglishDraftMatch = Regex(
            "(?i)^(.+?)\\s+ko\\s+(?:whatsapp\\s+(?:kar\\s*do|krdo|bhej\\s*do)|sms\\s+(?:kar\\s*do|krdo)|bol\\s*do|bata\\s*do|message\\s*(?:kar\\s*do|krdo|bhej\\s*do)|msg\\s*(?:kar\\s*do|krdo))\\s+(?:ki\\s+)?(.+)$"
        ).find(lower)
        if (hinglishDraftMatch != null) {
            val recipient = hinglishDraftMatch.groupValues[1].trim(' ', ',', '.')
            val body = hinglishDraftMatch.groupValues[2].trim(' ', ',', '.')
            val app = when {
                lower.contains("whatsapp business") -> "WhatsApp Business"
                lower.contains("sms") -> "SMS"
                else -> "WhatsApp"
            }
            if (recipient.isNotBlank() && body.isNotBlank()) {
                return RoutedIntent(
                    TargetDevice.Android,
                    "comm.draft",
                    mapOf("recipient" to recipient, "message" to body, "app" to app),
                    PermissionCategory.CategoryC_PersonalInformation,
                    false, text, lang
                )
            }
        }

        // "Main late ho raha hoon" / "I'm running late" quick flow
        if (lower.contains("late ho raha") || lower.contains("late ho rahi") || lower.contains("running late") || lower == "i am late") {
            val mins = Regex("(\\d+)\\s*(?:min|minute|minutes)").find(lower)?.groupValues?.get(1) ?: "15"
            return RoutedIntent(
                TargetDevice.Android,
                "comm.running_late",
                mapOf("minutes" to mins),
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang
            )
        }

        // "Remind me when I'm back at my laptop ..."
        if (lower.contains("back at my laptop") || lower.contains("back on my laptop") || lower.contains("laptop par wapas")) {
            val note = text
                .replace(Regex("(?i)^\\s*(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)[,\\s:]*"), "")
                .replace(Regex("(?i)remind\\s+me\\s+(?:when\\s+i'?m\\s+back\\s+(?:at|on)\\s+my\\s+laptop\\s*(?:to)?)?"), "")
                .trim(' ', ',', '.')
            return RoutedIntent(
                TargetDevice.Android,
                "reminder.laptop_return",
                mapOf("note" to note.ifBlank { "Follow up when back at laptop" }),
                PermissionCategory.CategoryB_DeviceOperations,
                false, text, lang
            )
        }

        // Answer / Decline Call (works without saying "Jarvis": "answer this", "decline call", "call uthao")
        if (lower == "answer" || lower == "answer this" || lower.contains("answer call") || lower.contains("pick up") || lower.contains("call utha")) {
            return RoutedIntent(TargetDevice.Android, "call.answer", emptyMap(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("decline") || lower.contains("reject call") || lower.contains("cut call") || lower.contains("call kaat") || lower.contains("hang up")) {
            return RoutedIntent(TargetDevice.Android, "call.decline", emptyMap(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        // Send Message / WhatsApp ("send message to Rahul hey bro" / "whatsapp Mom reached")
        val msgMatch = Regex("(?i)(?:send\\s+(?:a\\s+)?(?:whatsapp\\s+)?message\\s+to|whatsapp\\s+(?:to\\s+)?|message\\s+(?:to\\s+)?)\\s*([a-zA-Z0-9+]+)\\s+(.+)").find(lower)
        if (msgMatch != null) {
            val recipient = msgMatch.groupValues[1].trim()
            val body = msgMatch.groupValues[2].trim()
            val useWa = lower.contains("whatsapp")
            return RoutedIntent(
                TargetDevice.Android,
                "message.send",
                mapOf("recipient" to recipient, "message" to body, "whatsapp" to useWa.toString()),
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang
            )
        }

        // Place Call in Hinglish ("Rahul ko call karo", "Mummy ko phone lagao", "call Mom", "dial 9876543210")
        val hinglishCallMatch = Regex("(?i)^(.+?)\\s+ko\\s+(?:call|phone)\\s*(?:kar\\s*do|krdo|karo|kro|laga\\s*do|lagao|milao)$").find(lower)
        if (hinglishCallMatch != null) {
            val who = hinglishCallMatch.groupValues[1].trim(' ', ',', '.')
            if (who.isNotBlank()) {
                return RoutedIntent(TargetDevice.Android, "call.place", mapOf("target" to who), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
            }
        }
        val callMatch = Regex("(?i)(?:call|dial)\\s+(.+)").find(lower)
        if (callMatch != null && !lower.contains("answer") && !lower.contains("decline")) {
            val who = callMatch.groupValues[1].replace(Regex("(?i)\\b(karo|krdo|kro|ko|please)\\b"), "").trim()
            if (who.isNotBlank()) {
                return RoutedIntent(TargetDevice.Android, "call.place", mapOf("target" to who), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
            }
        }

        // Navigation & Route ("tell me the route for India Gate from my location")
        if (lower.contains("route") || lower.contains("directions") || lower.contains("navigate to") || lower.contains("rasta")) {
            val dest = text
                .replace(Regex("(?i)(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)|tell\\s*me\\s*(the\\s*)?|route\\s*(for|to)?|directions\\s*(for|to)?|navigate\\s*to|from\\s*my\\s*location|ka\\s*rasta\\s*batao|rasta|on\\s*laptop|on\\s*phone"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.', '?')
            if (dest.isNotBlank()) {
                val navTarget = if (mentionsLaptop) TargetDevice.Windows else TargetDevice.Android
                return RoutedIntent(navTarget, "maps.route", mapOf("destination" to dest), PermissionCategory.CategoryB_DeviceOperations, false, text, lang, needsDeviceClarification = !deviceExplicitlySpecified)
            }
        }

        // Start Coding routine -> ChatGPT + Antigravity + VS Code + WhatsApp on Laptop
        if (lower.contains("start coding") || lower.contains("coding start") || lower.contains("coding mode")) {
            return RoutedIntent(
                TargetDevice.Windows,
                "routine.start_coding",
                emptyMap(),
                PermissionCategory.CategoryB_DeviceOperations,
                false, text, lang
            )
        }

        // Standalone Siri-style Phone Song / Media Control (works WITHOUT laptop unless laptop is explicitly mentioned)
        val mediaTarget = if (mentionsLaptop) TargetDevice.Windows else TargetDevice.Android
        if (lower.contains("next song") || lower.contains("change song") || lower.contains("song change") ||
            lower.contains("skip song") || lower.contains("agla gana") || lower.contains("agla gaana") ||
            lower.contains("gaana badlo") || lower.contains("gana badlo") || lower == "next"
        ) {
            return RoutedIntent(mediaTarget, "media.control", mapOf("operation" to "next"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("previous song") || lower.contains("prev song") || lower.contains("pichla gana") ||
            lower.contains("pichla gaana") || lower == "previous"
        ) {
            return RoutedIntent(mediaTarget, "media.control", mapOf("operation" to "previous"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("pause song") || lower.contains("pause music") || lower.contains("gaana roko") ||
            lower.contains("gana roko") || lower.contains("stop music") || lower == "pause"
        ) {
            return RoutedIntent(mediaTarget, "media.control", mapOf("operation" to "pause"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("resume music") || lower.contains("play music") || lower.contains("gaana chalao") || lower == "resume") {
            return RoutedIntent(mediaTarget, "media.control", mapOf("operation" to "play"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        // Standalone Siri-style Phone Search ("search ...", "... dhundho", "google ...", "what is ...", "who is ...")
        if (!mentionsLaptop && (lower.startsWith("search ") || lower.startsWith("google ") ||
                lower.startsWith("what is ") || lower.startsWith("who is ") ||
                lower.contains("dhundho") || lower.contains("dhundh") || lower.contains("find out "))
        ) {
            val q = text
                .replace(Regex("(?i)^\\s*(hello\\s+|hey\\s+|ok\\s+)?(one\\s*plus|1\\+|jarvis)[,\\s:]*"), "")
                .replace(Regex("(?i)\\b(search\\s*(for|about)?|google\\s*(pe|par|karo|kro)?|dhundho|dhundh\\s*do|find\\s*out)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.', '?')
            if (q.isNotBlank()) {
                return RoutedIntent(TargetDevice.Android, "web.search", mapOf("query" to q), PermissionCategory.CategoryA_Basic, false, text, lang)
            }
        }

        // Play Song / Video on YouTube ("play kesariya on youtube")
        if ((lower.startsWith("play ") || lower.contains("song") || lower.contains("bajao")) && !lower.contains("play music") && !lower.contains("play_pause")) {
            val query = text
                .replace(Regex("(?i)(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)|\\bplay\\b|on\\s*youtube|youtube\\s*(par|pe)?|bajao|song|gaana|gana|chalao|on\\s*(my\\s*)?laptop|on\\s*(my\\s*)?phone"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.')
            if (query.isNotBlank()) {
                val playTarget = if (mentionsLaptop) TargetDevice.Windows else TargetDevice.Android
                return RoutedIntent(playTarget, "youtube.play", mapOf("query" to query), PermissionCategory.CategoryB_DeviceOperations, false, text, lang, needsDeviceClarification = !deviceExplicitlySpecified)
            }
        }

        // Calendar block ("block my calendar for Team Meeting")
        if (lower.contains("calendar") && (lower.ContainsOr("block", "schedule", "add", "event"))) {
            val title = text
                .replace(Regex("(?i)(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)|block\\s*(my\\s*)?calendar\\s*(for|on)?|schedule|add\\s*to\\s*calendar|calendar|on\\s*laptop|on\\s*phone"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.')
            val calTarget = if (mentionsLaptop) TargetDevice.Windows else TargetDevice.Android
            return RoutedIntent(calTarget, "calendar.create", mapOf("title" to title.ifBlank { "Blocked Time" }), PermissionCategory.CategoryB_DeviceOperations, false, text, lang, needsDeviceClarification = !deviceExplicitlySpecified)
        }

        // Timer ("set timer for 5 minutes")
        val timerMatch = Regex("(?i)timer\\s*(?:for\\s*)?(\\d+)").find(lower)
        if (timerMatch != null) {
            return RoutedIntent(TargetDevice.Android, "clock.timer", mapOf("minutes" to timerMatch.groupValues[1]), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        // ChatGPT with prompt: "chatgpt open krke uske andr ... likh do"
        if (lower.contains("chatgpt") || lower.contains("chat gpt")) {
            val cleaned = text
                .replace(Regex("(?i)(hey\\s+)?jarvis|chat\\s*gpt|open\\s*(karke|krke|karo|kro|kar|kr)?|kholo|khol\\s*ke|uske\\s*(andar|andr|mein|me)|likh\\s*(dena|do|de)?|type\\s*(karo|kro|kar|kr)?|pucho|\\bask\\b|on\\s*(my\\s*)?laptop"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.', ':')
            return RoutedIntent(
                target = TargetDevice.Windows,
                action = "browser.chatgpt",
                parameters = mapOf("prompt" to cleaned),
                category = PermissionCategory.CategoryB_DeviceOperations,
                isEmergencyLockdown = false,
                originalText = text,
                detectedLanguage = lang
            )
        }

        // Delete allowlisted file/folder on laptop (Category D - ALWAYS requires explicit confirmation)
        if ((lower.contains("delete") || lower.contains("hata do") || lower.contains("remove")) &&
            (lower.contains("file") || lower.contains("folder") || lower.contains("pdf") || lower.contains("document") || mentionsLaptop)) {
            val targetName = text
                .replace(Regex("(?i)^\\s*(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)[,\\s:]*"), "")
                .replace(Regex("(?i)\\b(delete|remove|hata\\s*do|hatao|kar\\s*do|kr\\s*do|karo|kro|krde|karde|file|folder|laptop|computer|pc|windows|se|me|mein|m|par|pe|mere|mera|ye|ko|from|my|the|on)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.', ':')
            if (targetName.isNotBlank()) {
                return RoutedIntent(
                    TargetDevice.Windows,
                    "files.delete",
                    mapOf("folder" to "all", "file" to targetName),
                    PermissionCategory.CategoryD_SensitiveActions,
                    false, text, lang
                )
            }
        }

        // Download file from laptop to phone (SHA-256 verified)
        if ((lower.contains("download") || lower.contains("phone mein bhej") || lower.contains("phone me bhej")) &&
            !lower.contains("update")) {
            val targetName = text
                .replace(Regex("(?i)^\\s*(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)[,\\s:]*"), "")
                .replace(Regex("(?i)\\b(download|bhej\\s*do|bhejo|kar\\s*do|kr\\s*do|karo|kro|krde|karde|file|folder|laptop|computer|pc|phone|mobile|se|me|mein|m|par|pe|mere|mera|ye|ko|from|to|my|the|on)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.', ':')
            if (targetName.isNotBlank()) {
                return RoutedIntent(
                    TargetDevice.Windows,
                    "files.download",
                    mapOf("folder" to "all", "file" to targetName),
                    PermissionCategory.CategoryC_PersonalInformation,
                    false, text, lang
                )
            }
        }

        // Find / Search folder or file across allowlisted directories
        if ((lower.contains("dhundh") || lower.contains("dhund") || lower.contains("find ") || lower.contains("search ")) &&
            (lower.contains("folder") || lower.contains("file") || lower.contains("pdf") || lower.contains("document") || lower.contains("downloads") || lower.contains("desktop"))) {
            val q = text
                .replace(Regex("(?i)^\\s*(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)[,\\s:]*"), "")
                .replace(Regex("(?i)\\b(dhundh|dhund|find|search|kar\\s*do|kr\\s*do|kar\\s*ke|krke|karo|kro|do|de|folder|file|laptop|computer|pc|windows|phone|mobile|se|me|mein|m|par|pe|mere|mera|ye|ko|in|from|my|the|on)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.', ':')
            return RoutedIntent(
                TargetDevice.Windows,
                "files.search",
                mapOf("folder" to "all", "query" to q),
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang
            )
        }

        // Open allowlisted folder or file by name
        if ((lower.contains("folder") || lower.contains("file")) &&
            (lower.contains("open") || lower.contains("khol") || lower.contains("dikhao")) &&
            !lower.contains("latest pdf")) {
            val targetName = text
                .replace(Regex("(?i)^\\s*(hey\\s+|ok\\s+)?(one\\s*plus|jarvis)[,\\s:]*"), "")
                .replace(Regex("(?i)\\b(open|kholo|khol|dikhao|kar\\s*do|kr\\s*do|karo|kro|krde|karde|folder|file|laptop|computer|pc|windows|se|me|mein|m|par|pe|mere|mera|ye|ko|in|from|my|the|on)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim(' ', ',', '.', ':')
            if (targetName.isNotBlank()) {
                return RoutedIntent(
                    TargetDevice.Windows,
                    "files.open",
                    mapOf("folder" to "all", "file" to targetName),
                    PermissionCategory.CategoryC_PersonalInformation,
                    false, text, lang
                )
            }
        }

        if (lower.contains("kahan hai") || lower.contains("where is") || lower.contains("location") || lower.contains("locate")) {
            val locTarget = when {
                mentionsLaptop -> TargetDevice.Windows
                mentionsPhone -> TargetDevice.Android
                else -> TargetDevice.Both
            }
            return RoutedIntent(locTarget, "location.get", emptyMap(), PermissionCategory.CategoryC_PersonalInformation, false, text, lang)
        }

        if (lower.contains("battery") || lower.contains("charge")) {
            return RoutedIntent(target, "system.battery", emptyMap(), PermissionCategory.CategoryA_Basic, false, text, lang)
        }

        if (lower.contains("storage") || lower.contains("disk") || lower.contains("space")) {
            return RoutedIntent(TargetDevice.Windows, "system.storage", emptyMap(), PermissionCategory.CategoryA_Basic, false, text, lang)
        }

        if (lower.contains("ring") || lower.contains("bajao")) {
            return RoutedIntent(target, "device.ring", emptyMap(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        if (Regex("\\bunlock\\b").containsMatchIn(lower)) {
            return RoutedIntent(target, "device.unlock", emptyMap(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        if (Regex("\\block\\b").containsMatchIn(lower)) {
            return RoutedIntent(target, "device.lock", emptyMap(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        if (lower.contains("shutdown") || lower.contains("shut down")) {
            return RoutedIntent(TargetDevice.Windows, "power.shutdown", emptyMap(), PermissionCategory.CategoryD_SensitiveActions, false, text, lang)
        }
        if (lower.contains("restart") || lower.contains("reboot")) {
            return RoutedIntent(TargetDevice.Windows, "power.restart", emptyMap(), PermissionCategory.CategoryD_SensitiveActions, false, text, lang)
        }
        if (lower.contains("logout") || lower.contains("log out")) {
            return RoutedIntent(TargetDevice.Windows, "power.logout", emptyMap(), PermissionCategory.CategoryD_SensitiveActions, false, text, lang)
        }
        if (lower.contains("screenshot")) {
            return RoutedIntent(TargetDevice.Windows, "screen.capture", emptyMap(), PermissionCategory.CategoryC_PersonalInformation, false, text, lang)
        }

        // Volume & Media
        if (lower.contains("mute")) {
            return RoutedIntent(TargetDevice.Windows, "media.volume", mapOf("operation" to "mute"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("volume up") || lower.contains("awaz badha")) {
            return RoutedIntent(TargetDevice.Windows, "media.volume", mapOf("operation" to "up", "steps" to "5"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("volume down") || lower.contains("awaz kam")) {
            return RoutedIntent(TargetDevice.Windows, "media.volume", mapOf("operation" to "down", "steps" to "5"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("pause") || lower.contains("play music") || lower.contains("resume")) {
            return RoutedIntent(TargetDevice.Windows, "media.control", mapOf("operation" to "play_pause"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }
        if (lower.contains("next track") || lower.contains("next song") || lower.contains("agla gana")) {
            return RoutedIntent(TargetDevice.Windows, "media.control", mapOf("operation" to "next"), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        // Files & Folders
        if (lower.contains("latest pdf") || (lower.contains("downloads") && lower.contains("pdf"))) {
            return RoutedIntent(
                TargetDevice.Windows,
                "files.open",
                mapOf("folder" to "downloads", "file" to "latest_pdf"),
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang
            )
        }
        if ((lower.contains("document") || lower.contains("note")) && (lower.contains("create") || lower.contains("banao") || lower.contains("likh"))) {
            return RoutedIntent(
                TargetDevice.Windows,
                "files.create_note",
                mapOf("title" to "Jarvis_Mobile_Note", "content" to text),
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang
            )
        }
        if (lower.contains("downloads") && (lower.contains("open") || lower.contains("khol"))) {
            return RoutedIntent(TargetDevice.Windows, "files.open", mapOf("folder" to "downloads", "file" to ""), PermissionCategory.CategoryC_PersonalInformation, false, text, lang)
        }
        if (lower.contains("documents") && (lower.contains("open") || lower.contains("khol"))) {
            return RoutedIntent(TargetDevice.Windows, "files.open", mapOf("folder" to "documents", "file" to ""), PermissionCategory.CategoryC_PersonalInformation, false, text, lang)
        }

        // Open / Close Apps & Web Apps (asks Laptop vs Phone if ambiguous for cross-platform apps!)
        val crossPlatformApps = setOf("whatsapp", "gmail", "youtube", "chrome", "spotify", "settings", "maps", "instagram")
        val allowedApps = listOf(
            "whatsapp", "gmail", "youtube", "chrome", "edge", "notepad", "calculator",
            "explorer", "vscode", "spotify", "settings", "taskmanager", "github",
            "drive", "maps", "instagram", "linkedin"
        )
        for (app in allowedApps) {
            if (lower.contains(app)) {
                if (lower.contains("close") || lower.contains("band")) {
                    return RoutedIntent(TargetDevice.Windows, "app.close", mapOf("app" to app), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
                }
                val appTarget = if (mentionsPhone && !mentionsLaptop) TargetDevice.Android else TargetDevice.Windows
                val ambiguous = !deviceExplicitlySpecified && app in crossPlatformApps
                return RoutedIntent(appTarget, "app.open", mapOf("app" to app), PermissionCategory.CategoryB_DeviceOperations, false, text, lang, needsDeviceClarification = ambiguous)
            }
        }

        // Web Search
        if (lower.startsWith("search ") || lower.contains("google ") || lower.contains("search kr") || lower.contains("search kar")) {
            val q = text.replace(Regex("(?i)(hey\\s+)?jarvis|search|google|karo|krdo|kro|for|on\\s*laptop"), " ").replace(Regex("\\s+"), " ").trim()
            return RoutedIntent(TargetDevice.Windows, "browser.search", mapOf("query" to q.ifBlank { text }), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        return RoutedIntent(
            target = TargetDevice.Windows,
            action = "ai.chat",
            parameters = mapOf("prompt" to text),
            category = PermissionCategory.CategoryA_Basic,
            isEmergencyLockdown = false,
            originalText = text,
            detectedLanguage = lang
        )
    }

    private fun String.ContainsOr(vararg words: String): Boolean = words.any { this.contains(it) }

    private fun detectLanguage(lower: String): String {
        val hinglish = listOf("kholo", "khol", "kar do", "krdo", "kro", "kitni", "kahan", "mera", "mere", "dono", "batao", "bhejo", "dikhao", "banao", "likh")
        if (hinglish.any { lower.contains(it) }) return "Hinglish"
        if (lower.any { it in '\u0900'..'\u097F' }) return "Hindi"
        return "English"
    }
}
