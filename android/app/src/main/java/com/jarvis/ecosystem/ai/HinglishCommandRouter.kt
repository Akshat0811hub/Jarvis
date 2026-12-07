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
            .replace(Regex("^(hey\\s+)?jarvis[,\\s:]*"), "")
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
        val mentionsLaptop = lower.contains("laptop") || lower.contains("pc") || lower.contains("windows")
        val mentionsBoth = lower.contains("dono") || lower.contains("both") || (mentionsPhone && mentionsLaptop)

        val target = when {
            mentionsBoth -> TargetDevice.Both
            mentionsPhone && !mentionsLaptop -> TargetDevice.Android
            else -> TargetDevice.Windows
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

        if (lower.contains("unlock")) {
            return RoutedIntent(target, "device.unlock", emptyMap(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
        }

        if (lower.contains("lock")) {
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

        // Open / Close Apps & Web Apps (Laptop + Phone)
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
                return RoutedIntent(appTarget, "app.open", mapOf("app" to app), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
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

    private fun detectLanguage(lower: String): String {
        val hinglish = listOf("kholo", "khol", "kar do", "krdo", "kro", "kitni", "kahan", "mera", "mere", "dono", "batao", "bhejo", "dikhao", "banao", "likh")
        if (hinglish.any { lower.contains(it) }) return "Hinglish"
        if (lower.any { it in '\u0900'..'\u097F' }) return "Hindi"
        return "English"
    }
}
