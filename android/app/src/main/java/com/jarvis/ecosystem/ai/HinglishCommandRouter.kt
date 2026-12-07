package com.jarvis.ecosystem.ai

import com.jarvis.ecosystem.model.PermissionCategory
import com.jarvis.ecosystem.model.RoutedIntent
import com.jarvis.ecosystem.model.TargetDevice

/**
 * Device-aware Hindi, English, and Hinglish natural command router.
 * Maps voice/text instructions strictly to typed commands — never arbitrary shell.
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
            mentionsLaptop && !mentionsPhone -> TargetDevice.Windows
            mentionsPhone && !mentionsLaptop -> TargetDevice.Android
            else -> TargetDevice.Windows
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

        if (lower.contains("ring") || lower.contains("bajao")) {
            return RoutedIntent(target, "device.ring", emptyMap(), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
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
        if (lower.contains("screenshot")) {
            return RoutedIntent(TargetDevice.Windows, "screen.capture", emptyMap(), PermissionCategory.CategoryC_PersonalInformation, false, text, lang)
        }
        if (lower.contains("latest pdf") || (lower.contains("downloads") && lower.contains("pdf"))) {
            return RoutedIntent(
                TargetDevice.Windows,
                "files.open",
                mapOf("folder" to "downloads", "file" to "latest_pdf"),
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang
            )
        }
        if ((lower.contains("document") || lower.contains("note")) && (lower.contains("create") || lower.contains("banao"))) {
            return RoutedIntent(
                TargetDevice.Windows,
                "files.create_note",
                mapOf("title" to "Jarvis_Mobile_Note", "content" to text),
                PermissionCategory.CategoryC_PersonalInformation,
                false, text, lang
            )
        }

        val allowedApps = listOf("chrome", "edge", "notepad", "calculator", "explorer", "vscode", "spotify", "settings")
        for (app in allowedApps) {
            if (lower.contains(app) && (lower.contains("open") || lower.contains("kholo") || lower.contains("start"))) {
                return RoutedIntent(TargetDevice.Windows, "app.open", mapOf("app" to app), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
            }
            if (lower.contains(app) && (lower.contains("close") || lower.contains("band"))) {
                return RoutedIntent(TargetDevice.Windows, "app.close", mapOf("app" to app), PermissionCategory.CategoryB_DeviceOperations, false, text, lang)
            }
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
        val hinglish = listOf("kholo", "kar do", "kitni", "kahan", "mera", "mere", "dono", "batao", "bhejo", "dikhao", "banao")
        if (hinglish.any { lower.contains(it) }) return "Hinglish"
        if (lower.any { it in '\u0900'..'\u097F' }) return "Hindi"
        return "English"
    }
}
