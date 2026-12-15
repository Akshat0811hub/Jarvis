package com.jarvis.ecosystem.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.jarvis.ecosystem.ai.HinglishCommandRouter
import com.jarvis.ecosystem.location.PhoneLocationEngine
import com.jarvis.ecosystem.model.*
import com.jarvis.ecosystem.network.JarvisMeshClient
import com.jarvis.ecosystem.pairing.PairingQrParser
import com.jarvis.ecosystem.pairing.QrParseResult
import com.jarvis.ecosystem.security.OtaReleaseManifest
import com.jarvis.ecosystem.security.OtaVerifier
import com.jarvis.ecosystem.security.SecureVault
import com.jarvis.ecosystem.service.CallbackReminder
import com.jarvis.ecosystem.service.CommunicationDraft
import com.jarvis.ecosystem.service.DraftTone
import com.jarvis.ecosystem.service.HandsFreeVoiceListener
import com.jarvis.ecosystem.service.JarvisConnectionService
import com.jarvis.ecosystem.service.JarvisDeviceAdminReceiver
import com.jarvis.ecosystem.service.JarvisNotificationListener
import com.jarvis.ecosystem.service.JarvisRuntime
import com.jarvis.ecosystem.service.MessageAppChoice
import com.jarvis.ecosystem.service.PhoneAssistantActions
import com.jarvis.ecosystem.service.PhoneRingController
import com.jarvis.ecosystem.service.SmartContactCandidate
import com.jarvis.ecosystem.service.SmartPhoneNumberNormalizer
import androidx.core.app.NotificationCompat
import android.app.NotificationManager
import com.jarvis.ecosystem.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

private enum class MainTab(val label: String) {
    Home("Home"),
    Control("Control"),
    Files("Files"),
    FindMy("Find My"),
    More("More")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JarvisApp(
    vault: SecureVault,
    meshClient: JarvisMeshClient,
    locationEngine: PhoneLocationEngine,
    voiceLaunchTrigger: Int = 0,
    sharedTextFromIntent: String? = null,
    sharedImageUriFromIntent: Uri? = null,
    onConsumeSharedPayload: () -> Unit = {},
    onSpeak: (String) -> Unit,
    onStartVoiceInput: ((Result<String>) -> Unit) -> Unit,
    onVerifyLocalOwner: (String, (Boolean) -> Unit) -> Unit,
    onRequestCameraPermission: ((Boolean) -> Unit) -> Unit,
    onRunOnDeviceMicCalibration: ((Result<String>) -> Unit) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val initialPaired = remember { vault.loadPairedLaptop() }
    var pairedLaptops by remember { mutableStateOf(vault.loadPairedLaptops()) }
    var pairedLaptop by remember { mutableStateOf(initialPaired) }
    var activeTab by remember { mutableStateOf(MainTab.Home) }
    var activeSubScreen by remember { mutableStateOf<JarvisScreen?>(if (initialPaired == null) JarvisScreen.DevicePairing else null) }

    // Observe service-owned runtime state (survives screen lock & Activity recreation)
    val serviceConnState by JarvisRuntime.connectionState.collectAsState()
    val serviceStatusLabel by JarvisRuntime.statusLabel.collectAsState()
    val serviceFailureReason by JarvisRuntime.lastFailureReason.collectAsState()
    val serviceLastSeen by JarvisRuntime.lastSeenUtc.collectAsState()
    val serviceRunning by JarvisRuntime.serviceRunning.collectAsState()
    val serviceFileIndex by JarvisRuntime.offlineFileIndex.collectAsState()
    val deliveryTimeline by JarvisRuntime.deliveryHistory.collectAsState()
    val incomingDrafts by JarvisRuntime.incomingDrafts.collectAsState()
    val reminders by JarvisRuntime.reminders.collectAsState()

    // Signature Command-to-Draft & Smart Contact Chooser state
    var activeDraft by remember { mutableStateOf<CommunicationDraft?>(null) }
    var contactChoices by remember { mutableStateOf<List<SmartContactCandidate>>(emptyList()) }
    var pendingDraftQuery by remember { mutableStateOf("") }
    var draftStatusNote by remember { mutableStateOf("") }
    var savedContactAliases by remember { mutableStateOf<Map<String, SmartContactCandidate>>(emptyMap()) }
    var pinnedFavorites by remember { mutableStateOf<List<SmartContactCandidate>>(emptyList()) }
    var showRunningLateCard by remember { mutableStateOf(false) }
    var runningLateMinutes by remember { mutableStateOf("15") }
    var runningLateDestination by remember { mutableStateOf("") }

    var connectionState by remember { mutableStateOf(serviceConnState) }
    var lockdownActive by remember { mutableStateOf(vault.isLockdownActive()) }
    var locationPaused by remember { mutableStateOf(vault.isLocationSharingPaused()) }
    var lostDeviceMode by remember { mutableStateOf(vault.isLostDeviceModeActive()) }
    var speakResponses by remember { mutableStateOf(vault.isSpeakResponsesEnabled()) }
    var lastConnectedUtc by remember { mutableStateOf(serviceLastSeen ?: vault.getLastConnectedUtc()) }
    var watchVerifiedOnWrist by remember { mutableStateOf(false) }
    var watchTestStatus by remember { mutableStateOf("") }
    var healthRefreshTick by remember { mutableStateOf(0) }

    var phoneLocation by remember { mutableStateOf<DeviceLocationReport?>(null) }
    var laptopLocation by remember { mutableStateOf<DeviceLocationReport?>(null) }
    var locationSyncFeedback by remember { mutableStateOf("") }

    var commandInput by remember { mutableStateOf("") }
    var commandStatusLabel by remember { mutableStateOf("READY") }
    var transcript by remember {
        mutableStateOf(
            listOf(
                if (vault.isLockdownActive())
                    "SECURITY: Persisted Emergency Lockdown is active. Remote access is blocked until OS owner verification."
                else
                    "JARVIS: Ready on ${vault.localIdentity.deviceName}. English, Hindi & Hinglish commands supported."
            )
        )
    }
    var activityLogs by remember { mutableStateOf(listOf<ActivityLogItem>()) }
    var pendingConfirmation by remember { mutableStateOf<Pair<CommandRequest, String>?>(null) }
    var pendingDeviceChoice by remember { mutableStateOf<RoutedIntent?>(null) }
    var confirmDeleteDialog by remember { mutableStateOf<String?>(null) } // "location" or "memory"

    // Hands-Free Wake-Word state (explicit opt-in, persisted)
    var handsFreeEnabled by remember { mutableStateOf(vault.isHandsFreeEnabled()) }
    var wakePhrase by remember { mutableStateOf(vault.getWakePhrase()) }
    var handsFreeStatus by remember { mutableStateOf(if (vault.isHandsFreeEnabled()) "Starting Hands-Free..." else "Hands-Free Mic OFF") }

    // Pairing state (empty IP field by default — no hardcoded address!)
    var pairLanIp by remember { mutableStateOf(pairedLaptop?.lanEndpoint ?: "") }
    var pairVpnIp by remember { mutableStateOf(pairedLaptop?.vpnEndpoint ?: "") }
    var pairCode by remember { mutableStateOf("") }
    var pairStatus by remember { mutableStateOf("Scan the QR code shown in Windows J.A.R.V.I.S. or enter your laptop IP and 6-digit code.") }
    var isPairingBusy by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }

    // Files & Agent state
    var offlineFileIndex by remember { mutableStateOf(vault.loadOfflineFileIndex()) }
    var pendingFileRequests by remember { mutableStateOf(vault.loadPendingFileRequests()) }
    var fileSearchQuery by remember { mutableStateOf("") }
    var selectedFolderFilter by remember { mutableStateOf("all") }
    var fileTransferStatus by remember { mutableStateOf("") }
    var chatGptPromptInput by remember { mutableStateOf("") }
    var webSearchInput by remember { mutableStateOf("") }
    var memories by remember { mutableStateOf(vault.loadMemories()) }
    var voiceCalibration by remember { mutableStateOf(vault.getVoiceCalibrationSummary()) }
    var voiceStatus by remember { mutableStateOf("") }

    // Verified OTA updater state (reads actual installed version from PackageManager)
    val (installedVersionCode, installedVersionName) = remember { OtaVerifier.getInstalledVersion(context) }
    var otaStatus by remember { mutableStateOf("Installed v$installedVersionName ($installedVersionCode)") }
    var availableOta by remember { mutableStateOf<OtaReleaseManifest?>(null) }
    var otaProgress by remember { mutableStateOf<Int?>(null) }
    var otaNeedsInstallPerm by remember { mutableStateOf(false) }

    val animationsEnabled = remember {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        }.getOrDefault(true)
    }

    fun analyzeBitmapWithVision(bitmap: Bitmap, sourceLabel: String) {
        if (lockdownActive) {
            transcript = transcript + "SECURITY: Remote vision is blocked while Emergency Lockdown is active."
            return
        }
        val question = commandInput.trim().ifBlank { "Explain clearly what is in this photo." }
        commandInput = ""
        transcript = transcript + "YOU: [$sourceLabel] $question"
        commandStatusLabel = "ANALYZING PHOTO LOCALLY..."

        scope.launch {
            val b64 = withContext(Dispatchers.IO) {
                val maxDim = 1024
                val scale = minOf(1f, maxDim.toFloat() / maxOf(bitmap.width, bitmap.height).coerceAtLeast(1))
                val scaled = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * scale).toInt().coerceAtLeast(1),
                        (bitmap.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else bitmap
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
                Base64.getEncoder().encodeToString(out.toByteArray())
            }

            val req = CommandRequest(
                commandId = UUID.randomUUID().toString(),
                action = "ai.vision",
                parameters = mapOf("prompt" to question, "imageBase64" to b64)
            )
            meshClient.sendCommand(req)
                .onSuccess { resp ->
                    val statusTag = if (resp.success) "VISION COMPLETE" else "VISION ERROR"
                    commandStatusLabel = statusTag
                    transcript = transcript + "JARVIS: ${resp.message}"
                    activityLogs = (listOf(ActivityLogItem(Instant.now().toString().take(19), "Laptop", "ai.vision", resp.success, question)) + activityLogs).take(100)
                    if (speakResponses && resp.success) onSpeak(resp.message)
                }
                .onFailure { err ->
                    commandStatusLabel = "FAILED"
                    transcript = transcript + "JARVIS: [VISION FAILED] ${err.message}"
                }
        }
    }

    val galleryPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                }
                if (bmp != null) {
                    analyzeBitmapWithVision(bmp, "Gallery Photo")
                } else {
                    transcript = transcript + "JARVIS: Could not read the selected image."
                }
            }
        }
    }

    val cameraCaptureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bmp ->
        if (bmp != null) {
            analyzeBitmapWithVision(bmp, "Camera Photo")
        }
    }

    // Keep Compose state synced with JarvisConnectionService's single-owner tunnel
    LaunchedEffect(serviceConnState, serviceLastSeen, serviceFileIndex) {
        connectionState = serviceConnState
        if (serviceLastSeen != null) lastConnectedUtc = serviceLastSeen
        if (serviceFileIndex != null) offlineFileIndex = serviceFileIndex
    }

    LaunchedEffect(connectionState) {
        if (!lockdownActive && (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely)) {
            meshClient.checkOtaUpdate().onSuccess { manifest ->
                if (OtaVerifier.isUpdateNewer(manifest.versionCode, installedVersionCode)) {
                    availableOta = manifest
                    otaStatus = "Signed update v${manifest.versionName} available from ${pairedLaptop?.deviceName ?: "laptop"}."
                } else {
                    availableOta = null
                    otaStatus = "Up to date (v$installedVersionName)."
                }
            }
        }
    }

    fun logEvent(action: String, allowed: Boolean, summary: String) {
        activityLogs = listOf(ActivityLogItem(Instant.now().toString().take(19), vault.localIdentity.deviceName, action, allowed, summary)) + activityLogs.take(49)
    }

    fun triggerLockdown(reason: String) {
        meshClient.triggerLockdown(reason)
        lockdownActive = true
        connectionState = ConnectionState.AccessDenied
        val msg = "EMERGENCY LOCKDOWN persisted: active remote sessions revoked, reconnect & pairing blocked until OS owner verification. Local features remain available."
        transcript = transcript + "SECURITY: $msg"
        logEvent("security.lockdown", true, msg)
        onSpeak("Emergency lockdown active.")
    }

    fun restoreLockdownWithOwnerAuth() {
        onVerifyLocalOwner("Verify your phone PIN, pattern, or fingerprint to unlock J.A.R.V.I.S. Emergency Lockdown") { verified ->
            if (verified) {
                meshClient.restoreAfterOwnerVerification()
                lockdownActive = false
                connectionState = ConnectionState.Reconnecting
                JarvisConnectionService.start(context, JarvisConnectionService.ACTION_RECONNECT_NOW)
                val msg = "[CONFIRMED] Owner verified. Emergency Lockdown unlocked — establishing fresh encrypted session."
                transcript = transcript + "SECURITY: $msg"
                logEvent("security.lockdown_restore", true, msg)
                onSpeak("Emergency lockdown unlocked.")
            } else {
                val msg = "[DENIED] Owner verification cancelled or failed. Emergency Lockdown remains active."
                transcript = transcript + "SECURITY: $msg"
                logEvent("security.lockdown_restore", false, msg)
            }
        }
    }

    fun openDraftComposer(recipientQuery: String, initialBody: String, preferredApp: MessageAppChoice = MessageAppChoice.WhatsApp) {
        pendingDraftQuery = recipientQuery
        val matches = PhoneAssistantActions.resolveContactCandidates(context, recipientQuery, savedContactAliases)
        if (matches.size > 1) {
            contactChoices = matches
            activeDraft = CommunicationDraft(
                draftId = "draft-${UUID.randomUUID().toString().take(8)}",
                recipientName = recipientQuery,
                recipientNumberE164 = "",
                lastFour = "",
                app = preferredApp,
                tone = DraftTone.Personal,
                body = initialBody,
                status = "Choose contact"
            )
            draftStatusNote = "Found ${matches.size} contacts matching '$recipientQuery'. Select one below:"
        } else {
            contactChoices = emptyList()
            val single = matches.firstOrNull()
            val norm = single?.let { SmartPhoneNumberNormalizer.normalize(it.normalizedE164) }
            activeDraft = CommunicationDraft(
                draftId = "draft-${UUID.randomUUID().toString().take(8)}",
                recipientName = single?.displayName ?: recipientQuery.ifBlank { "Recipient" },
                recipientNumberE164 = single?.normalizedE164 ?: "",
                lastFour = single?.lastFour ?: "",
                app = single?.preferredApp ?: preferredApp,
                tone = DraftTone.Personal,
                body = initialBody,
                status = "Draft ready",
                needsCountryCode = norm?.needsCountryCodeConfirmation == true
            )
            draftStatusNote = if (single != null) "Draft ready for ${single.displayName} (${single.phoneLabel} ••••${single.lastFour})."
            else "No exact contact match for '$recipientQuery' — enter number or grant Contacts permission."
        }
    }

    fun executeResolvedIntent(intent: RoutedIntent) {
        if (intent.action == "comm.draft") {
            val rec = intent.parameters["recipient"] ?: ""
            val body = intent.parameters["message"] ?: ""
            val app = when (intent.parameters["app"]?.lowercase()) {
                "whatsapp business" -> MessageAppChoice.WhatsAppBusiness
                "sms" -> MessageAppChoice.SMS
                else -> MessageAppChoice.WhatsApp
            }
            openDraftComposer(rec, body, app)
            commandStatusLabel = "DRAFT READY"
            transcript = transcript + "JARVIS: Prepared ${app.label} draft for '$rec'."
            return
        }
        if (intent.action == "comm.running_late") {
            runningLateMinutes = intent.parameters["minutes"] ?: "15"
            showRunningLateCard = true
            commandStatusLabel = "RUNNING LATE"
            transcript = transcript + "JARVIS: Choose who to notify about running $runningLateMinutes min late."
            return
        }
        if (intent.action == "reminder.laptop_return") {
            val note = intent.parameters["note"] ?: "Follow up at laptop"
            JarvisRuntime.addOrUpdateReminder(
                CallbackReminder(
                    id = "rem-${UUID.randomUUID().toString().take(8)}",
                    contactName = "Laptop Return",
                    phoneE164 = "",
                    note = note,
                    triggerKind = "Back at my laptop",
                    dueAtEpochMs = null,
                    triggerOnLaptopReconnect = true
                )
            )
            commandStatusLabel = "REMINDER SAVED"
            transcript = transcript + "JARVIS: Will remind you once when you're back at your laptop: \"$note\"."
            return
        }
        if (intent.isEmergencyLockdown) {
            triggerLockdown("Voice/command lockdown")
            return
        }

        if (intent.target == TargetDevice.Android && intent.action == "system.battery") {
            val (pct, charging) = locationEngine.getBatteryInfo()
            val msg = "[CONFIRMED] Phone battery: ${pct ?: "?"}% (${if (charging == true) "Charging" else "Battery"})."
            commandStatusLabel = "CONFIRMED"
            transcript = transcript + "JARVIS: $msg"
            logEvent("system.battery", true, msg)
            onSpeak(msg)
            return
        }

        if (intent.target == TargetDevice.Android && intent.action == "location.get") {
            val loc = locationEngine.captureCurrentLocation()
            phoneLocation = loc
            val msg = "[CONFIRMED] Phone location (${loc.status}): ${loc.latitude ?: "N/A"}, ${loc.longitude ?: "N/A"}."
            commandStatusLabel = "CONFIRMED"
            transcript = transcript + "JARVIS: $msg"
            logEvent("location.get", true, msg)
            onSpeak(msg)
            return
        }

        if (intent.target == TargetDevice.Android && intent.action == "app.open") {
            val alias = intent.parameters["app"]?.lowercase() ?: ""
            val pkg = when (alias) {
                "whatsapp" -> "com.whatsapp"
                "gmail" -> "com.google.android.gm"
                "youtube" -> "com.google.android.youtube"
                "chrome" -> "com.android.chrome"
                "instagram" -> "com.instagram.android"
                "maps" -> "com.google.android.apps.maps"
                "spotify" -> "com.spotify.music"
                "settings" -> "com.android.settings"
                else -> null
            }
            val launch = pkg?.let { context.packageManager.getLaunchIntentForPackage(it) }
            val msg = if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(launch) }
                "[CONFIRMED] Opened $alias on phone."
            } else {
                "[FAILED] $alias is not installed on this phone."
            }
            commandStatusLabel = if (launch != null) "CONFIRMED" else "FAILED"
            transcript = transcript + "JARVIS: $msg"
            logEvent("app.open", launch != null, msg)
            onSpeak(msg)
            return
        }

        // Phone-native Siri/Alexa actions (works 100% standalone WITHOUT laptop!)
        if (intent.target == TargetDevice.Android && intent.action in setOf(
                "call.answer", "call.decline", "call.place", "message.send",
                "maps.route", "youtube.play", "calendar.create", "clock.timer",
                "media.control", "media.volume", "web.search"
            )
        ) {
            val (ok, resMsg) = when (intent.action) {
                "call.answer" -> PhoneAssistantActions.answerIncomingCall(context)
                "call.decline" -> PhoneAssistantActions.declineCall(context)
                "call.place" -> {
                    val targetName = intent.parameters["target"] ?: ""
                    val matches = PhoneAssistantActions.resolveContactCandidates(context, targetName, savedContactAliases)
                    if (matches.size == 1) {
                        PhoneAssistantActions.callContact(context, matches.first().normalizedE164)
                    } else if (matches.size > 1) {
                        openDraftComposer(targetName, "")
                        Pair(true, "Found ${matches.size} contacts for '$targetName'. Tap your contact above to call.")
                    } else {
                        PhoneAssistantActions.callContact(context, targetName)
                    }
                }
                "message.send" -> PhoneAssistantActions.sendMessage(
                    context,
                    intent.parameters["recipient"] ?: "",
                    intent.parameters["message"] ?: "",
                    intent.parameters["whatsapp"] == "true"
                )
                "maps.route" -> PhoneAssistantActions.navigateTo(context, intent.parameters["destination"] ?: "")
                "youtube.play" -> PhoneAssistantActions.playOnYouTube(context, intent.parameters["query"] ?: "")
                "calendar.create" -> PhoneAssistantActions.createCalendarEvent(context, intent.parameters["title"] ?: "Blocked Time")
                "clock.timer" -> PhoneAssistantActions.setTimer(context, intent.parameters["minutes"]?.toIntOrNull() ?: 5)
                "media.control" -> PhoneAssistantActions.controlPhoneMedia(context, intent.parameters["operation"] ?: "play_pause")
                "media.volume" -> PhoneAssistantActions.adjustPhoneVolume(context, intent.parameters["operation"] ?: "up")
                "web.search" -> PhoneAssistantActions.searchOnPhone(context, intent.parameters["query"] ?: "")
                else -> Pair(false, "Unsupported phone action.")
            }
            commandStatusLabel = if (ok) "CONFIRMED" else "PERMISSION / ERROR"
            val formatted = "[${if (ok) "CONFIRMED" else "FAILED"}] $resMsg"
            transcript = transcript + "JARVIS: $formatted"
            logEvent(intent.action, ok, resMsg)
            onSpeak(resMsg)
            return
        }

        // Start Coding routine -> ChatGPT + Antigravity + VS Code + WhatsApp on Laptop
        if (intent.action == "routine.start_coding") {
            scope.launch {
                val apps = listOf("chatgpt", "antigravity", "vscode", "whatsapp")
                var opened = 0
                for (app in apps) {
                    val r = meshClient.sendCommand(
                        CommandRequest(UUID.randomUUID().toString(), "app.open", mapOf("app" to app))
                    )
                    if (r.isSuccess && r.getOrNull()?.success == true) opened++
                }
                val summary = if (opened > 0) {
                    "[CONFIRMED] Start Coding launched ($opened/4 apps: ChatGPT, Antigravity, VS Code, WhatsApp)."
                } else {
                    "[OFFLINE] Laptop not reachable right now. Ensure Tailscale is ON on both devices."
                }
                commandStatusLabel = if (opened > 0) "CONFIRMED" else "OFFLINE"
                transcript = transcript + "JARVIS: $summary"
                logEvent("routine.start_coding", opened > 0, summary)
                onSpeak(if (opened > 0) "Started coding setup on laptop." else "Laptop is offline.")
            }
            return
        }

        if (lockdownActive) {
            commandStatusLabel = "BLOCKED (LOCKDOWN)"
            val msg = "[BLOCKED] Emergency Lockdown is active. Verify owner identity in Security Centre to restore remote commands."
            transcript = transcript + "JARVIS: $msg"
            logEvent(intent.action, false, msg)
            return
        }

        if (intent.action == "files.download") {
            val folder = intent.parameters["folder"] ?: "all"
            val fileQuery = intent.parameters["file"] ?: ""
            commandStatusLabel = "DOWNLOADING (SHA-256)..."
            scope.launch {
                meshClient.downloadFileFromLaptop(folder, fileQuery)
                    .onSuccess { (name, bytes) ->
                        val out = File(context.getExternalFilesDir(null), name)
                        out.writeBytes(bytes)
                        commandStatusLabel = "DOWNLOADED"
                        val msg = "[CONFIRMED] Downloaded '$name' (${bytes.size / 1024} KB, SHA-256 verified) to phone."
                        transcript = transcript + "JARVIS: $msg"
                        logEvent("files.download", true, msg)
                        onSpeak("Downloaded $name to your phone.")
                    }
                    .onFailure { err ->
                        commandStatusLabel = "DOWNLOAD FAILED"
                        val msg = "[FAILED] Could not download '$fileQuery': ${err.message}"
                        transcript = transcript + "JARVIS: $msg"
                        logEvent("files.download", false, msg)
                    }
            }
            return
        }

        commandStatusLabel = "SENT → AWAITING LAPTOP"
        scope.launch {
            val req = CommandRequest(UUID.randomUUID().toString(), intent.action, intent.parameters)
            val result = meshClient.sendCommand(req)
            result.onSuccess { res ->
                if (res.requiresConfirmation && res.confirmationToken != null) {
                    commandStatusLabel = "CONFIRMATION REQUIRED"
                    pendingConfirmation = Pair(req, res.confirmationToken)
                    transcript = transcript + "JARVIS: Confirmation required for sensitive action '${intent.action}'."
                } else {
                    commandStatusLabel = if (res.success) "CONFIRMED EXECUTED" else "FAILED"
                    val prefix = if (res.success) "[CONFIRMED]" else "[FAILED]"
                    transcript = transcript + "JARVIS: $prefix ${res.message}"
                    logEvent(intent.action, res.success, res.message)
                    onSpeak(res.message)
                }
            }.onFailure { err ->
                commandStatusLabel = "OFFLINE / FAILED"
                val msg = "[OFFLINE] Laptop did not confirm execution (${err.message})."
                transcript = transcript + "JARVIS: $msg"
                logEvent(intent.action, false, msg)
            }
        }
    }

    fun executeNaturalCommand(raw: String, allowDeviceClarification: Boolean = true) {
        if (raw.isBlank()) return

        // Handle spoken/typed follow-up if JARVIS asked "Laptop or Phone?"
        val awaiting = pendingDeviceChoice
        if (awaiting != null) {
            val ans = raw.lowercase().trim()
            when {
                ans.contains("laptop") || ans.contains("pc") || ans.contains("windows") -> {
                    pendingDeviceChoice = null
                    transcript = transcript + "YOU: Laptop"
                    executeResolvedIntent(awaiting.copy(target = TargetDevice.Windows, needsDeviceClarification = false))
                    return
                }
                ans.contains("phone") || ans.contains("mobile") || ans.contains("oneplus") -> {
                    pendingDeviceChoice = null
                    transcript = transcript + "YOU: Phone"
                    executeResolvedIntent(awaiting.copy(target = TargetDevice.Android, needsDeviceClarification = false))
                    return
                }
                ans.contains("cancel") || ans.contains("never mind") || ans.contains("chhodo") -> {
                    pendingDeviceChoice = null
                    transcript = transcript + "JARVIS: Cancelled."
                    return
                }
            }
            pendingDeviceChoice = null
        }

        transcript = transcript + "YOU: $raw"
        val intent = HinglishCommandRouter.route(raw)

        // If user didn't specify Laptop vs Phone for a cross-device action, ask clearly!
        if (allowDeviceClarification && intent.needsDeviceClarification && pairedLaptop != null) {
            pendingDeviceChoice = intent
            commandStatusLabel = "CHOOSE DEVICE"
            val prompt = "Should I run '${intent.originalText}' on your Laptop or on your Phone?"
            transcript = transcript + "JARVIS: $prompt"
            onSpeak("Should I open that on your laptop or phone?")
            return
        }

        executeResolvedIntent(intent)
    }

    // Auto-fetch pinned favorite contacts (Mom, Dad, Mannat, Nishu 6 May, harshit pookie 8th oct) from phone
    LaunchedEffect(Unit) {
        val fetched = withContext(Dispatchers.IO) { PhoneAssistantActions.fetchPinnedFavoriteContacts(context) }
        if (fetched.isNotEmpty()) {
            pinnedFavorites = fetched
            val aliasMap = mutableMapOf<String, SmartContactCandidate>()
            aliasMap.putAll(savedContactAliases)
            for (fav in fetched) {
                val tag = (fav.aliasTag ?: fav.displayName).lowercase()
                aliasMap[tag] = fav
                aliasMap[fav.displayName.lowercase()] = fav
                // Add first-word shorthand ("nishu", "harshit", "mannat", "mom", "dad")
                val firstWord = tag.substringBefore(" ").trim()
                if (firstWord.length >= 3 && !aliasMap.containsKey(firstWord)) {
                    aliasMap[firstWord] = fav
                }
            }
            savedContactAliases = aliasMap
        }
    }

    // Auto-start voice listening when launched from NoiseFit Endeavour Pro lower button or Quick Settings Tile
    LaunchedEffect(voiceLaunchTrigger) {
        if (voiceLaunchTrigger > 0) {
            activeSubScreen = null
            activeTab = MainTab.Home
            commandStatusLabel = "WATCH VOICE LISTENING..."
            onStartVoiceInput { res ->
                res.onSuccess { spoken ->
                    val low = spoken.lowercase()
                    when {
                        low.contains("start coding") -> {
                            transcript = transcript + "YOU (WATCH): $spoken"
                            executeNaturalCommand("start coding")
                        }
                        low.contains("focus timer") || low.contains("start focus") -> {
                            transcript = transcript + "YOU (WATCH): $spoken"
                            val (_, msg) = PhoneAssistantActions.setTimer(context, 25)
                            transcript = transcript + "JARVIS: $msg"
                            if (speakResponses) onSpeak(msg)
                        }
                        low.contains("laptop status") || low.contains("morning brief") -> {
                            transcript = transcript + "YOU (WATCH): $spoken"
                            executeNaturalCommand("Jarvis, laptop ki battery kitni hai?")
                        }
                        else -> executeNaturalCommand(spoken)
                    }
                }.onFailure { err ->
                    commandStatusLabel = "WATCH VOICE READY"
                    transcript = transcript + "JARVIS: ${err.message}"
                }
            }
        }
    }

    val handsFreeListener = remember {
        HandsFreeVoiceListener(
            context = context,
            getWakePhrase = { wakePhrase },
            isAwaitingFollowUp = { pendingDeviceChoice != null },
            onStatusChanged = { st -> handsFreeStatus = st },
            onWakeDetectedAwaitCommand = {
                handsFreeStatus = "YES SIR • SPEAK YOUR COMMAND..."
                commandStatusLabel = "YES SIR • LISTENING"
                transcript = transcript + "JARVIS: Yes sir, listening..."
                onSpeak("Yes sir")
            },
            onCommandRecognized = { spoken ->
                executeNaturalCommand(spoken, allowDeviceClarification = true)
            }
        )
    }

    DisposableEffect(handsFreeEnabled, lockdownActive) {
        if (handsFreeEnabled && !lockdownActive) {
            handsFreeListener.start()
        } else {
            handsFreeListener.stop()
        }
        onDispose { handsFreeListener.stop() }
    }

    // Category D Confirmation Dialog
    pendingConfirmation?.let { (req, token) ->
        AlertDialog(
            onDismissRequest = { pendingConfirmation = null },
            containerColor = CharcoalSurface,
            title = { Text("Confirm Sensitive Action", color = WarningAmber, fontWeight = FontWeight.Bold) },
            text = { Text("Approve executing '${req.action}' on your Windows laptop?", color = TextPrimary) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                    onClick = {
                        pendingConfirmation = null
                        commandStatusLabel = "SENT CONFIRMED"
                        scope.launch {
                            val confirmed = req.copy(userConfirmed = true, confirmationToken = token)
                            meshClient.sendCommand(confirmed).onSuccess { r ->
                                commandStatusLabel = if (r.success) "CONFIRMED EXECUTED" else "FAILED"
                                transcript = transcript + "JARVIS: [${if (r.success) "CONFIRMED" else "FAILED"}] ${r.message}"
                                logEvent(req.action, r.success, r.message)
                            }
                        }
                    }
                ) { Text("Confirm", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirmation = null }) { Text("Cancel", color = TextSecondary) }
            }
        )
    }

    // Privacy Deletion Confirmation Dialog
    confirmDeleteDialog?.let { kind ->
        AlertDialog(
            onDismissRequest = { confirmDeleteDialog = null },
            containerColor = CharcoalSurface,
            title = { Text(if (kind == "location") "Delete Location History?" else "Delete Local Memory?", color = DangerRed, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    if (kind == "location") "This permanently deletes all cached location records on this phone."
                    else "This permanently deletes all encrypted local memory entries.",
                    color = TextPrimary
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                    onClick = {
                        if (kind == "location") {
                            vault.clearLocationHistory()
                            phoneLocation = null
                            locationSyncFeedback = "Location history deleted."
                        } else {
                            vault.clearAllMemories()
                            memories = emptyMap()
                        }
                        confirmDeleteDialog = null
                    }
                ) { Text("Delete Permanently", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteDialog = null }) { Text("Cancel", color = TextSecondary) }
            }
        )
    }

    val isFirstTimePairing = pairedLaptop == null && activeSubScreen == JarvisScreen.DevicePairing

    Scaffold(
        containerColor = CanvasBlack,
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = CharcoalSurface),
                navigationIcon = {
                    if (activeSubScreen != null && !isFirstTimePairing) {
                        TextButton(onClick = { activeSubScreen = null; showQrScanner = false }) {
                            Text("← Back", color = AccentTeal, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                },
                title = {
                    Column {
                        Text(
                            text = activeSubScreen?.title ?: "J.A.R.V.I.S.",
                            color = TextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                lockdownActive -> "LOCKDOWN • REMOTE BLOCKED"
                                pairedLaptop == null -> "UNPAIRED • SETUP REQUIRED"
                                connectionState == ConnectionState.ConnectedLocally -> "LAN ACTIVE • ${pairedLaptop?.deviceName}"
                                connectionState == ConnectionState.ConnectedRemotely -> "TAILSCALE • ${pairedLaptop?.deviceName}"
                                else -> "${connectionState.name.uppercase()} • ${pairedLaptop?.deviceName}"
                            },
                            color = when {
                                lockdownActive -> DangerRed
                                connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely -> AccentTeal
                                else -> WarningAmber
                            },
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    if (!isFirstTimePairing) {
                        if (lockdownActive) {
                            TextButton(onClick = { restoreLockdownWithOwnerAuth() }) {
                                Text("UNLOCK", color = AccentTeal, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            }
                        } else {
                            TextButton(onClick = { triggerLockdown("Top bar emergency button") }) {
                                Text("LOCKDOWN", color = DangerRed, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            }
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (!isFirstTimePairing) {
                NavigationBar(containerColor = CharcoalSurface, contentColor = TextPrimary) {
                    MainTab.entries.forEach { tab ->
                        val selected = activeSubScreen == null && activeTab == tab
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                activeSubScreen = null
                                showQrScanner = false
                                activeTab = tab
                            },
                            icon = {
                                Box(
                                    modifier = Modifier
                                        .size(if (selected) 9.dp else 6.dp)
                                        .clip(CircleShape)
                                        .background(if (selected) AccentTeal else TextSecondary)
                                )
                            },
                            label = {
                                Text(
                                    tab.label,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = AccentTeal,
                                selectedTextColor = AccentTeal,
                                unselectedTextColor = TextSecondary,
                                indicatorColor = ElevatedSurface
                            )
                        )
                    }
                }
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp)
        ) {
            // SUB-SCREENS (First-Time Pairing or More sub-routes)
            if (activeSubScreen != null) {
                when (activeSubScreen) {
                    JarvisScreen.DevicePairing -> item {
                        ConsoleCard("Pair with Windows J.A.R.V.I.S.") {
                            Text(pairStatus, color = TextSecondary, fontSize = 12.sp)
                            Spacer(Modifier.height(10.dp))

                            if (showQrScanner) {
                                QrScannerView(
                                    onQrScanned = { rawQr ->
                                        showQrScanner = false
                                        when (val parsed = PairingQrParser.parse(rawQr)) {
                                            is QrParseResult.Invalid -> {
                                                pairStatus = parsed.reason
                                            }
                                            is QrParseResult.Expired -> {
                                                pairStatus = "QR code expired (${parsed.offer.expiresAtUtc}). Click 'Generate Fresh Pairing QR & Code' on Windows."
                                            }
                                            is QrParseResult.Valid -> {
                                                val offer = parsed.offer
                                                pairLanIp = offer.lanEndpoint ?: ""
                                                pairVpnIp = offer.vpnEndpoint ?: ""
                                                pairCode = offer.oneTimeCode
                                                val targetHost = offer.lanEndpoint ?: offer.vpnEndpoint ?: ""
                                                isPairingBusy = true
                                                pairStatus = "QR verified! Approval pending on ${offer.deviceName} — click Yes on your laptop..."
                                                scope.launch {
                                                    meshClient.pairWithLaptop(targetHost, offer.port, offer.oneTimeCode, offer.vpnEndpoint, expectedQrOffer = offer)
                                                        .onSuccess { paired ->
                                                            pairedLaptops = vault.loadPairedLaptops()
                                                            pairedLaptop = paired
                                                            isPairingBusy = false
                                                            val st = meshClient.connectAndAuthenticate()
                                                            connectionState = st
                                                            pairStatus = "Connected ($st) to ${paired.deviceName}!"
                                                            activeSubScreen = null
                                                            activeTab = MainTab.Home
                                                        }
                                                        .onFailure { err ->
                                                            isPairingBusy = false
                                                            pairStatus = err.message ?: "Pairing failed."
                                                        }
                                                }
                                            }
                                        }
                                    }
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(onClick = { showQrScanner = false }, modifier = Modifier.fillMaxWidth()) {
                                    Text("Close QR Scanner")
                                }
                            } else {
                                Button(
                                    onClick = {
                                        onRequestCameraPermission { granted ->
                                            if (granted) showQrScanner = true
                                            else pairStatus = "Camera permission denied. Grant Camera permission or use manual IP + code below."
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !isPairingBusy
                                ) { Text("Scan Windows QR Code") }
                            }

                            Spacer(Modifier.height(14.dp))
                            Text("Manual Fallback", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Spacer(Modifier.height(6.dp))
                            OutlinedTextField(
                                value = pairLanIp,
                                onValueChange = { pairLanIp = it },
                                label = { Text("Laptop LAN IP (e.g. from Windows Pairing screen)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = pairVpnIp,
                                onValueChange = { pairVpnIp = it },
                                label = { Text("Tailscale IP (optional, 100.x.y.z)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = pairCode,
                                onValueChange = { pairCode = it },
                                label = { Text("6-Digit One-Time Code") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                enabled = !isPairingBusy,
                                onClick = {
                                    isPairingBusy = true
                                    pairStatus = "Approval pending — click Yes on your Windows laptop..."
                                    scope.launch {
                                        meshClient.pairWithLaptop(pairLanIp.trim(), 8443, pairCode.trim(), pairVpnIp.trim().ifBlank { null })
                                            .onSuccess { paired ->
                                                pairedLaptops = vault.loadPairedLaptops()
                                                pairedLaptop = paired
                                                isPairingBusy = false
                                                val st = meshClient.connectAndAuthenticate()
                                                connectionState = st
                                                pairStatus = "Paired & connected ($st) to ${paired.deviceName}!"
                                                activeSubScreen = null
                                                activeTab = MainTab.Home
                                            }
                                            .onFailure { err ->
                                                isPairingBusy = false
                                                pairStatus = err.message ?: "Pairing failed."
                                            }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (isPairingBusy) "Waiting for Laptop Approval..." else "Pair & Connect Manually") }

                            if (isFirstTimePairing) {
                                Spacer(Modifier.height(8.dp))
                                TextButton(
                                    onClick = { activeSubScreen = null; activeTab = MainTab.Home },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Continue in Local-Only Mode", color = TextSecondary) }
                            }
                        }
                    }

                    JarvisScreen.ConnectionSettings, JarvisScreen.DeviceManagement -> item {
                        ConsoleCard("Connection & Private OTA Updater") {
                            val lap = pairedLaptop
                            if (lap == null) {
                                Text("No laptop paired yet.", color = WarningAmber)
                                Spacer(Modifier.height(8.dp))
                                Button(onClick = { activeSubScreen = JarvisScreen.DevicePairing }) { Text("Pair Laptop Now") }
                            } else {
                                Text(
                                    "Laptop: ${lap.deviceName}\nID: ${lap.deviceId}\nLAN: ${lap.lanEndpoint ?: "None"}\nTailscale: ${lap.vpnEndpoint ?: "Not set"}\nState: $connectionState",
                                    color = TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                                Spacer(Modifier.height(10.dp))
                                OutlinedTextField(
                                    value = pairVpnIp,
                                    onValueChange = { pairVpnIp = it },
                                    label = { Text("Laptop Tailscale IP (100.x.y.z)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    enabled = !lockdownActive,
                                    onClick = {
                                        pairedLaptop = meshClient.updateVpnEndpoint(pairVpnIp)
                                        meshClient.resumeAutoConnect()
                                        scope.launch { connectionState = meshClient.connectAndAuthenticate() }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Save Tailscale IP & Reconnect") }
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        enabled = !lockdownActive,
                                        onClick = {
                                            meshClient.resumeAutoConnect()
                                            scope.launch { connectionState = meshClient.connectAndAuthenticate() }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Reconnect") }
                                    OutlinedButton(
                                        onClick = { meshClient.disconnect(); connectionState = ConnectionState.Offline },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Pause") }
                                }
                            }

                            Spacer(Modifier.height(16.dp))
                            Text("Private Signed OTA Updater", color = AccentTeal, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text(otaStatus, color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
                            otaProgress?.let { pct ->
                                LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), color = AccentTeal)
                            }
                            if (otaNeedsInstallPerm) {
                                OutlinedButton(
                                    onClick = {
                                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        runCatching { context.startActivity(intent) }
                                    },
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
                                ) { Text("Grant Install Unknown Apps Permission") }
                            }
                            Button(
                                enabled = !lockdownActive && otaProgress == null,
                                onClick = {
                                    scope.launch {
                                        otaNeedsInstallPerm = false
                                        otaStatus = "Checking authenticated signed manifest..."
                                        meshClient.checkOtaUpdate().onSuccess { manifest ->
                                            if (!OtaVerifier.isUpdateNewer(manifest.versionCode, installedVersionCode)) {
                                                otaStatus = "Up to date: installed v$installedVersionName ($installedVersionCode), laptop has v${manifest.versionName} (${manifest.versionCode})."
                                                return@onSuccess
                                            }
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                                                otaNeedsInstallPerm = true
                                                otaStatus = "Permission required: allow 'Install unknown apps' for J.A.R.V.I.S. first."
                                                return@onSuccess
                                            }
                                            otaProgress = 0
                                            otaStatus = "Streaming v${manifest.versionName} & verifying SHA-256..."
                                            val otaDir = File(context.cacheDir, "ota")
                                            meshClient.downloadVerifiedOtaApk(otaDir, manifest) { pct -> otaProgress = pct }
                                                .onSuccess { apkFile ->
                                                    otaProgress = null
                                                    val verifyRes = OtaVerifier.verifyDownloadedApk(context, apkFile, manifest)
                                                    if (verifyRes.isFailure) {
                                                        apkFile.delete()
                                                        otaStatus = "Verification failed: ${verifyRes.exceptionOrNull()?.message}"
                                                        return@onSuccess
                                                    }
                                                    otaStatus = "Verified package, certificate, version & SHA-256! Launching installer..."
                                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
                                                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                                                        setDataAndType(uri, "application/vnd.android.package-archive")
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    }
                                                    runCatching { context.startActivity(installIntent) }
                                                        .onFailure { otaStatus = "Installer launch failed: ${it.message}" }
                                                }
                                                .onFailure { err ->
                                                    otaProgress = null
                                                    otaStatus = err.message ?: "Download failed."
                                                }
                                        }.onFailure { err ->
                                            otaStatus = err.message ?: "Update check failed."
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (availableOta != null) "Install Verified v${availableOta!!.versionName}" else "Check for Signed Update")
                            }
                        }
                    }

                    JarvisScreen.VoiceEnrolment -> item {
                        ConsoleCard("Hands-Free Wake Phrase & Mic Calibration") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(checked = handsFreeEnabled, onCheckedChange = { enabled ->
                                    handsFreeEnabled = enabled
                                    vault.setHandsFreeEnabled(enabled)
                                })
                                Spacer(Modifier.width(10.dp))
                                Text("Hands-Free Mic (Opt-In: Say '$wakePhrase')", color = TextPrimary, fontSize = 13.sp)
                            }
                            Text(handsFreeStatus, color = if (handsFreeEnabled) AccentTeal else TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.padding(vertical = 6.dp))
                            OutlinedTextField(
                                value = wakePhrase,
                                onValueChange = {
                                    wakePhrase = it
                                    vault.setWakePhrase(it)
                                },
                                label = { Text("Wake Phrase (default: hey oneplus)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = voiceCalibration ?: "No on-device mic calibration recorded.",
                                color = if (voiceCalibration != null) AccentTeal else TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp
                            )
                            if (voiceStatus.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(voiceStatus, color = WarningAmber, fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    voiceStatus = "Recording 1-second on-device mic check..."
                                    onRunOnDeviceMicCalibration { res ->
                                        res.onSuccess { summary ->
                                            voiceCalibration = summary
                                            voiceStatus = "Calibration complete (raw audio discarded immediately)."
                                        }.onFailure { err ->
                                            voiceStatus = err.message ?: "Calibration failed."
                                        }
                                    }
                                }, modifier = Modifier.weight(1f)) { Text("Run 1s Mic Check") }
                                if (voiceCalibration != null) {
                                    OutlinedButton(onClick = {
                                        vault.deleteVoiceCalibrationData()
                                        voiceCalibration = null
                                        voiceStatus = "On-device calibration data deleted."
                                    }) { Text("Delete Data", color = DangerRed) }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(checked = speakResponses, onCheckedChange = {
                                    speakResponses = it
                                    vault.setSpeakResponsesEnabled(it)
                                })
                                Spacer(Modifier.width(10.dp))
                                Text("Speak J.A.R.V.I.S. responses (Persisted)", color = TextPrimary, fontSize = 13.sp)
                            }
                        }
                    }

                    JarvisScreen.SecurityCentre -> item {
                        ConsoleCard("Security Centre & Persisted Lockdown") {
                            Text(
                                if (lockdownActive)
                                    "LOCKDOWN ACTIVE: Remote pairing, reconnect, commands, and updates are blocked across restarts. Local-only phone controls remain available."
                                else
                                    "Hardware-backed Android Keystore protects your device identity. Zero root, zero public ports.",
                                color = if (lockdownActive) DangerRed else TextSecondary,
                                fontSize = 12.sp
                            )
                            Spacer(Modifier.height(12.dp))
                            if (!lockdownActive) {
                                Button(
                                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                                    onClick = { triggerLockdown("Owner triggered from Security Centre") },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Trigger Emergency Lockdown", color = Color.White) }
                            } else {
                                Button(
                                    onClick = {
                                        onVerifyLocalOwner("Verify your phone screen lock to restore J.A.R.V.I.S. remote access.") { verified ->
                                            if (verified) {
                                                meshClient.restoreAfterOwnerVerification()
                                                lockdownActive = false
                                                connectionState = ConnectionState.Offline
                                                transcript = transcript + "SECURITY: Owner verified via OS credential prompt. Lockdown cleared — establishing fresh session..."
                                                scope.launch { connectionState = meshClient.connectAndAuthenticate() }
                                            } else {
                                                transcript = transcript + "SECURITY: OS owner verification failed or cancelled. Lockdown remains active."
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Restore Access (Verify Screen Lock)") }
                            }
                            Spacer(Modifier.height(10.dp))
                            OutlinedButton(
                                onClick = {
                                    vault.revokePairedLaptop(pairedLaptop?.deviceId)
                                    meshClient.disconnect()
                                    pairedLaptops = vault.loadPairedLaptops()
                                    pairedLaptop = vault.loadPairedLaptop()
                                    connectionState = ConnectionState.Offline
                                    if (pairedLaptop == null) activeSubScreen = JarvisScreen.DevicePairing
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Revoke Active Laptop Identity", color = DangerRed) }
                        }
                    }

                    JarvisScreen.PrivacyDashboard -> item {
                        ConsoleCard("Privacy & Data Controls") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(checked = locationPaused, onCheckedChange = {
                                    locationPaused = it
                                    locationEngine.isLocationSharingPaused = it
                                })
                                Spacer(Modifier.width(10.dp))
                                Text("Pause Phone Location Sharing (Persisted)", color = TextPrimary, fontSize = 13.sp)
                            }
                            Spacer(Modifier.height(12.dp))
                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                                onClick = { confirmDeleteDialog = "location" },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Delete Location History...", color = Color.White) }
                        }
                    }

                    JarvisScreen.PhoneControl -> item {
                        ConsoleCard("Phone Local & Native Controls") {
                            Button(onClick = { PhoneRingController.ringOnce(context) }, modifier = Modifier.fillMaxWidth()) { Text("Test Authorized Ringtone") }
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = {
                                val ok = JarvisDeviceAdminReceiver.lockPhoneIfAuthorized(context)
                                logEvent("device.lock", ok, if (ok) "Locked phone via Device Admin" else "Enable J.A.R.V.I.S. Device Admin in Android Settings")
                            }, modifier = Modifier.fillMaxWidth()) { Text("Lock Phone (Root-Free Device Admin)") }
                            Spacer(Modifier.height(12.dp))
                            Text("Permitted Recent Notifications (OTPs filtered):", color = AccentTeal, fontSize = 12.sp)
                            val notes = JarvisNotificationListener.recentSummaries
                            if (notes.isEmpty()) Text("No permitted notifications captured (opt-in Notification Access required).", color = TextSecondary, fontSize = 12.sp)
                            notes.take(5).forEach { Text("• $it", color = TextPrimary, fontSize = 12.sp) }
                        }
                    }

                    JarvisScreen.MemoryManagement -> item {
                        ConsoleCard("Encrypted Local Memory") {
                            if (memories.isEmpty()) Text("No local memory entries stored.", color = TextSecondary)
                            memories.forEach { (k, v) -> Text("• $k: $v", color = TextPrimary, fontSize = 12.sp) }
                            Spacer(Modifier.height(10.dp))
                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                                onClick = { confirmDeleteDialog = "memory" },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Delete All Memory...", color = Color.White) }
                        }
                    }

                    JarvisScreen.AutomationRoutines -> item {
                        ConsoleCard("Multi-Action Automation Routines") {
                            Button(onClick = {
                                executeNaturalCommand("open gmail")
                                executeNaturalCommand("open whatsapp")
                                executeNaturalCommand("open chatgpt")
                            }, modifier = Modifier.fillMaxWidth()) { Text("Work Mode (Gmail + WhatsApp + ChatGPT)") }
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { executeNaturalCommand("Jarvis, laptop lock kar do.") }, modifier = Modifier.fillMaxWidth()) {
                                Text("Leaving Desk (Lock Windows Laptop)")
                            }
                        }
                    }

                    JarvisScreen.ActivityHistory -> item {
                        ConsoleCard("Activity & Security Audit History") {
                            if (activityLogs.isEmpty()) Text("No events recorded yet.", color = TextSecondary)
                            activityLogs.forEach { item ->
                                Text(
                                    "[${item.timestamp.takeLast(8)}] [${if (item.allowed) "OK" else "DENY"}] ${item.action}: ${item.summary}",
                                    color = if (item.allowed) TextPrimary else DangerRed,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp,
                                    modifier = Modifier.padding(vertical = 3.dp)
                                )
                            }
                        }
                    }

                    else -> item {
                        ConsoleCard("J.A.R.V.I.S. Local AI") {
                            Text("Local-first Ollama runs on your paired Windows laptop. Responses never leave your devices by default.", color = TextSecondary, fontSize = 13.sp)
                        }
                    }
                }
            } else {
                // 5 PRIMARY BOTTOM TABS: Home, Control, Files, Find My, More
                when (activeTab) {
                    MainTab.Home -> {
                        if (lockdownActive) {
                            item {
                                Surface(
                                    color = DangerRed.copy(alpha = 0.14f),
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.2.dp, DangerRed),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.padding(14.dp)) {
                                        Text(
                                            "EMERGENCY LOCKDOWN ACTIVE",
                                            color = DangerRed,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            "Remote commands, pairing, and auto-reconnect are blocked. Verify with your phone PIN or fingerprint to unlock.",
                                            color = TextPrimary,
                                            fontSize = 12.sp
                                        )
                                        Spacer(Modifier.height(10.dp))
                                        Button(
                                            onClick = { restoreLockdownWithOwnerAuth() },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text("Unlock Lockdown (PIN / Fingerprint)")
                                        }
                                    }
                                }
                            }
                        }
                        // ANDROID PEOPLE: "CALL OR MESSAGE SOMEONE" + FAVORITES + NEEDS ATTENTION + SIGNATURE DRAFT CARD
                        item {
                            ConsoleCard("Call or message someone") {
                                val favoriteNames = listOf("Mummy", "Office wale Rahul", "Papa", "Bhai")
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(favoriteNames) { fav ->
                                        OutlinedButton(
                                            onClick = { openDraftComposer(fav, "") },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                        ) { Text(fav, fontSize = 12.sp) }
                                    }
                                    item {
                                        Button(
                                            onClick = { showRunningLateCard = !showRunningLateCard },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                        ) { Text("Running Late", fontSize = 12.sp) }
                                    }
                                }

                                // "Main late ho raha hoon" quick flow
                                if (showRunningLateCard) {
                                    Spacer(Modifier.height(10.dp))
                                    Surface(
                                        color = CanvasBlack,
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(1.dp, AccentTeal),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text("Main late ho raha hoon", color = AccentTeal, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                            Spacer(Modifier.height(6.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                OutlinedTextField(
                                                    value = runningLateMinutes,
                                                    onValueChange = { runningLateMinutes = it.filter { c -> c.isDigit() }.take(3) },
                                                    label = { Text("ETA (min)") },
                                                    singleLine = true,
                                                    modifier = Modifier.weight(0.4f)
                                                )
                                                OutlinedTextField(
                                                    value = runningLateDestination,
                                                    onValueChange = { runningLateDestination = it },
                                                    label = { Text("Person or place") },
                                                    singleLine = true,
                                                    modifier = Modifier.weight(0.6f)
                                                )
                                            }
                                            Spacer(Modifier.height(8.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(
                                                    onClick = {
                                                        val eta = runningLateMinutes.ifBlank { "15" }
                                                        val target = runningLateDestination.ifBlank { "Office wale Rahul" }
                                                        showRunningLateCard = false
                                                        openDraftComposer(target, "Main $eta minute late ho jaunga, on my way.")
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) { Text("Prepare Draft") }
                                                OutlinedButton(onClick = {
                                                    if (runningLateDestination.isNotBlank()) {
                                                        PhoneAssistantActions.navigateTo(context, runningLateDestination)
                                                    }
                                                }) { Text("Open Route") }
                                            }
                                        }
                                    }
                                }

                                // Signature Command-to-Draft / Contact Chooser Card
                                val draft = activeDraft
                                if (draft != null) {
                                    Spacer(Modifier.height(10.dp))
                                    Surface(
                                        color = ElevatedSurface,
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.2.dp, if (draft.status == "Opened on phone") ConfirmedMint else AccentTeal),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    "${draft.recipientName}${if (draft.lastFour.isNotBlank()) " ••••${draft.lastFour}" else ""}",
                                                    color = TextPrimary,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 14.sp
                                                )
                                                Text(
                                                    draft.status.uppercase(),
                                                    color = if (draft.status == "Opened on phone") ConfirmedMint else if (draft.status == "Failed") DangerRed else AccentTeal,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 10.5.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                            if (draftStatusNote.isNotBlank()) {
                                                Text(draftStatusNote, color = TextSecondary, fontSize = 11.5.sp, modifier = Modifier.padding(top = 3.dp))
                                            }

                                            // Contact Chooser when ambiguous
                                            if (contactChoices.isNotEmpty()) {
                                                Spacer(Modifier.height(6.dp))
                                                contactChoices.take(4).forEach { cand ->
                                                    OutlinedButton(
                                                        onClick = {
                                                            contactChoices = emptyList()
                                                            val chosen = cand.copy(preferredApp = draft.app)
                                                            if (pendingDraftQuery.isNotBlank()) {
                                                                savedContactAliases = savedContactAliases + (pendingDraftQuery.lowercase() to chosen)
                                                            }
                                                            activeDraft = draft.copy(
                                                                recipientName = cand.displayName,
                                                                recipientNumberE164 = cand.normalizedE164,
                                                                lastFour = cand.lastFour,
                                                                status = "Draft ready"
                                                            )
                                                            draftStatusNote = "Selected ${cand.displayName} (${cand.phoneLabel} ••••${cand.lastFour})."
                                                        },
                                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                                                    ) {
                                                        Text("${cand.displayName} • ${cand.phoneLabel} ••••${cand.lastFour}", fontSize = 12.sp)
                                                    }
                                                }
                                            }

                                            Spacer(Modifier.height(8.dp))
                                            // App selector: WhatsApp / WA Business / SMS
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                MessageAppChoice.entries.forEach { choice ->
                                                    val sel = draft.app == choice
                                                    if (sel) {
                                                        Button(
                                                            onClick = { activeDraft = draft.copy(app = choice) },
                                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                            modifier = Modifier.weight(1f)
                                                        ) { Text(choice.label, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                                    } else {
                                                        OutlinedButton(
                                                            onClick = { activeDraft = draft.copy(app = choice) },
                                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                            modifier = Modifier.weight(1f)
                                                        ) { Text(choice.label, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                                    }
                                                }
                                            }
                                            Spacer(Modifier.height(6.dp))
                                            if (draft.recipientNumberE164.isBlank() || draft.needsCountryCode) {
                                                OutlinedTextField(
                                                    value = draft.recipientNumberE164,
                                                    onValueChange = { activeDraft = draft.copy(recipientNumberE164 = it, needsCountryCode = false) },
                                                    label = { Text("Phone number (+91...)") },
                                                    singleLine = true,
                                                    modifier = Modifier.fillMaxWidth()
                                                )
                                                Spacer(Modifier.height(6.dp))
                                            }
                                            OutlinedTextField(
                                                value = draft.body,
                                                onValueChange = { activeDraft = draft.copy(body = it, status = "Draft ready") },
                                                label = { Text("Editable ${draft.app.label} draft (${draft.tone.label})") },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Spacer(Modifier.height(8.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Button(
                                                    onClick = {
                                                        val (st, msg) = PhoneAssistantActions.openMessageDraft(context, draft)
                                                        activeDraft = draft.copy(status = st)
                                                        draftStatusNote = msg
                                                        if (st == "Opened on phone") JarvisRuntime.removeDraft(draft.draftId)
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) { Text("Open ${draft.app.label}", fontSize = 11.5.sp, maxLines = 1) }
                                                OutlinedButton(onClick = {
                                                    val nextTone = if (draft.tone == DraftTone.Personal) DraftTone.Work else DraftTone.Personal
                                                    activeDraft = draft.copy(tone = nextTone)
                                                }) { Text(draft.tone.label, fontSize = 11.sp) }
                                                if (draft.recipientNumberE164.isNotBlank()) {
                                                    OutlinedButton(onClick = {
                                                        PhoneAssistantActions.openSystemDialer(context, draft.recipientName, draft.recipientNumberE164)
                                                    }) { Text("Call", fontSize = 11.sp) }
                                                }
                                                TextButton(onClick = { activeDraft = null; contactChoices = emptyList() }) {
                                                    Text("×", color = TextSecondary, fontSize = 14.sp)
                                                }
                                            }
                                        }
                                    }
                                }

                                // Needs Attention: Windows Reply Desk drafts & Callbacks/Follow-ups
                                val activeReminders = reminders.filter { !it.done }
                                if (incomingDrafts.isNotEmpty() || activeReminders.isNotEmpty()) {
                                    Spacer(Modifier.height(10.dp))
                                    Text("Needs attention", color = WarningAmber, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                    incomingDrafts.take(3).forEach { d ->
                                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text("Draft → ${d.recipientName} (${d.app.label})", color = TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                                Text(d.body.take(60), color = TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            TextButton(onClick = { activeDraft = d; draftStatusNote = "From ${d.sourceDevice}" }) {
                                                Text("Open", color = AccentTeal, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    activeReminders.take(3).forEach { rem ->
                                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                            Text("${rem.contactName} • ${rem.triggerKind}", color = TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                            Text(rem.note, color = TextSecondary, fontSize = 11.sp)
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                if (rem.phoneE164.isNotBlank()) {
                                                    TextButton(onClick = { PhoneAssistantActions.openSystemDialer(context, rem.contactName, rem.phoneE164) }) { Text("Call back", color = AccentTeal, fontSize = 11.sp) }
                                                }
                                                TextButton(onClick = { openDraftComposer(rem.contactName, rem.note) }) { Text("Message", color = AccentTeal, fontSize = 11.sp) }
                                                TextButton(onClick = { JarvisRuntime.snoozeReminder(rem.id, 30) }) { Text("Snooze", color = WarningAmber, fontSize = 11.sp) }
                                                TextButton(onClick = { JarvisRuntime.markReminderDone(rem.id) }) { Text("Done", color = ConfirmedMint, fontSize = 11.sp) }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // POCKET-TO-DESK SHARE MENU HANDOFF & SCREENSHOT-TO-ACTION
                        if (!sharedTextFromIntent.isNullOrBlank() || sharedImageUriFromIntent != null) {
                            item {
                                var shareResult by remember(sharedTextFromIntent, sharedImageUriFromIntent) { mutableStateOf("") }
                                var extractedOcr by remember(sharedImageUriFromIntent) { mutableStateOf("") }
                                ConsoleCard(if (sharedImageUriFromIntent != null) "Screenshot to Action (Shared Image)" else "Pocket-to-Desk Handoff (Shared Link/Note)") {
                                    if (!sharedTextFromIntent.isNullOrBlank()) {
                                        Text(sharedTextFromIntent.take(180), color = TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                        Spacer(Modifier.height(8.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(
                                                enabled = !lockdownActive,
                                                onClick = {
                                                    shareResult = "Sending to ${pairedLaptop?.deviceName ?: "laptop"}..."
                                                    scope.launch {
                                                        val req = CommandRequest(
                                                            UUID.randomUUID().toString(),
                                                            "handoff.send",
                                                            mapOf("title" to "Share Sheet Handoff", "content" to sharedTextFromIntent)
                                                        )
                                                        meshClient.sendCommand(req)
                                                            .onSuccess { resp ->
                                                                shareResult = resp.message
                                                                transcript = transcript + "JARVIS: [HANDOFF] ${resp.message}"
                                                            }
                                                            .onFailure { err -> shareResult = "Failed: ${err.message}" }
                                                    }
                                                },
                                                modifier = Modifier.weight(1f)
                                            ) { Text("Send to Laptop") }
                                            OutlinedButton(onClick = { onConsumeSharedPayload() }) { Text("Dismiss") }
                                        }
                                    }
                                    if (sharedImageUriFromIntent != null) {
                                        Text("Shared screenshot ready for local Ollama Vision OCR & project note.", color = TextSecondary, fontSize = 12.sp)
                                        Spacer(Modifier.height(8.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(
                                                enabled = !lockdownActive,
                                                onClick = {
                                                    shareResult = "Extracting text locally via Ollama Vision..."
                                                    scope.launch {
                                                        val bmp = withContext(Dispatchers.IO) {
                                                            runCatching {
                                                                context.contentResolver.openInputStream(sharedImageUriFromIntent)?.use { BitmapFactory.decodeStream(it) }
                                                            }.getOrNull()
                                                        }
                                                        if (bmp == null) {
                                                            shareResult = "Could not decode shared screenshot."
                                                        } else {
                                                            commandInput = "Extract all visible error text and summarize the issue concisely."
                                                            analyzeBitmapWithVision(bmp, "Shared Screenshot")
                                                            extractedOcr = "Vision analysis dispatched to laptop (see Assistant Console below)."
                                                            shareResult = extractedOcr
                                                        }
                                                    }
                                                },
                                                modifier = Modifier.weight(1f)
                                            ) { Text("Analyze & OCR") }
                                            OutlinedButton(
                                                enabled = !lockdownActive,
                                                onClick = {
                                                    val noteContent = transcript.lastOrNull()?.removePrefix("JARVIS: ") ?: "Shared screenshot note"
                                                    scope.launch {
                                                        val req = CommandRequest(
                                                            UUID.randomUUID().toString(),
                                                            "files.create_note",
                                                            mapOf("title" to "Screenshot_Action_${Instant.now().epochSecond}", "content" to noteContent)
                                                        )
                                                        meshClient.sendCommand(req)
                                                            .onSuccess { resp -> shareResult = resp.message }
                                                            .onFailure { err -> shareResult = "Note failed: ${err.message}" }
                                                    }
                                                }
                                            ) { Text("Save Note") }
                                            TextButton(onClick = { onConsumeSharedPayload() }) { Text("Close", color = TextSecondary) }
                                        }
                                    }
                                    if (shareResult.isNotBlank()) {
                                        Spacer(Modifier.height(6.dp))
                                        Text(shareResult, color = AccentTeal, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                    }
                                }
                            }
                        }

                        // SIGNATURE CENTERPIECE: PHONE <-> MULTI-LAPTOP DEVICE BRIDGE
                        item {
                            DeviceBridgeCard(
                                phoneName = vault.localIdentity.deviceName,
                                phoneBattery = locationEngine.getBatteryInfo().first,
                                laptop = pairedLaptop,
                                allLaptops = pairedLaptops,
                                connectionState = connectionState,
                                lockdownActive = lockdownActive,
                                lastConnectedUtc = lastConnectedUtc,
                                animatePulse = animationsEnabled,
                                onSelectLaptop = { targetLaptop ->
                                    if (targetLaptop.deviceId != pairedLaptop?.deviceId) {
                                        pairedLaptop = targetLaptop
                                        pairLanIp = targetLaptop.lanEndpoint ?: ""
                                        pairVpnIp = targetLaptop.vpnEndpoint ?: ""
                                        scope.launch {
                                            connectionState = meshClient.switchActiveLaptop(targetLaptop.deviceId)
                                        }
                                    }
                                },
                                onPairClick = {
                                    pairLanIp = ""
                                    pairVpnIp = ""
                                    pairCode = ""
                                    activeSubScreen = JarvisScreen.DevicePairing
                                }
                            )
                        }

                        // HANDS-FREE WAKE BAR + DEVICE CLARIFICATION CARD
                        item {
                            ConsoleCard("Hands-Free Voice (${wakePhrase.uppercase()})") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (handsFreeEnabled) "Listening for '$wakePhrase'" else "Hands-Free Mic is OFF",
                                            color = if (handsFreeEnabled) AccentTeal else TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                        Text(handsFreeStatus, color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                    }
                                    Switch(checked = handsFreeEnabled, onCheckedChange = { enabled ->
                                        handsFreeEnabled = enabled
                                        vault.setHandsFreeEnabled(enabled)
                                    })
                                }

                                pendingDeviceChoice?.let { pending ->
                                    Spacer(Modifier.height(10.dp))
                                    Surface(
                                        color = CanvasBlack,
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(1.dp, AccentTeal),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(
                                                "Where should I open '${pending.originalText}'?",
                                                color = TextPrimary,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 13.sp
                                            )
                                            Spacer(Modifier.height(8.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(
                                                    onClick = {
                                                        pendingDeviceChoice = null
                                                        executeResolvedIntent(pending.copy(target = TargetDevice.Windows, needsDeviceClarification = false))
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) { Text("On Laptop") }
                                                OutlinedButton(
                                                    onClick = {
                                                        pendingDeviceChoice = null
                                                        executeResolvedIntent(pending.copy(target = TargetDevice.Android, needsDeviceClarification = false))
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) { Text("On Phone") }
                                                TextButton(onClick = { pendingDeviceChoice = null }) {
                                                    Text("Cancel", color = TextSecondary, fontSize = 12.sp)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // COMMAND COMPOSER & TRANSCRIPT
                        item {
                            ConsoleCard("Assistant Console") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Execution State", color = TextSecondary, fontSize = 11.sp)
                                    Text(commandStatusLabel, color = AccentTeal, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.height(8.dp))
                                transcript.takeLast(6).forEach { line ->
                                    val isUser = line.startsWith("YOU:")
                                    val isSec = line.startsWith("SECURITY:")
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                                    ) {
                                        Surface(
                                            color = when {
                                                isUser -> AccentTeal.copy(alpha = 0.14f)
                                                isSec -> DangerRed.copy(alpha = 0.14f)
                                                else -> CanvasBlack
                                            },
                                            shape = RoundedCornerShape(12.dp),
                                            border = BorderStroke(
                                                0.8.dp,
                                                when {
                                                    isUser -> AccentTeal.copy(alpha = 0.45f)
                                                    isSec -> DangerRed.copy(alpha = 0.5f)
                                                    else -> ConsoleBorder
                                                }
                                            ),
                                            modifier = Modifier.widthIn(max = 310.dp)
                                        ) {
                                            Text(
                                                text = line.removePrefix("YOU: ").removePrefix("JARVIS: "),
                                                color = if (isUser) AccentTeal else if (isSec) DangerRed else TextPrimary,
                                                fontSize = 13.sp,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                            )
                                        }
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                                pendingDeviceChoice?.let { pending ->
                                    Surface(
                                        color = CanvasBlack,
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(1.2.dp, AccentTeal),
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(
                                                "Where should I run '${pending.originalText}'?",
                                                color = TextPrimary,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 13.sp
                                            )
                                            Spacer(Modifier.height(8.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(
                                                    onClick = {
                                                        pendingDeviceChoice = null
                                                        executeResolvedIntent(pending.copy(target = TargetDevice.Windows, needsDeviceClarification = false))
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) { Text("On Laptop") }
                                                OutlinedButton(
                                                    onClick = {
                                                        pendingDeviceChoice = null
                                                        executeResolvedIntent(pending.copy(target = TargetDevice.Android, needsDeviceClarification = false))
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) { Text("On Phone") }
                                                TextButton(onClick = { pendingDeviceChoice = null }) {
                                                    Text("Cancel", color = TextSecondary, fontSize = 12.sp)
                                                }
                                            }
                                        }
                                    }
                                }
                                OutlinedTextField(
                                    value = commandInput,
                                    onValueChange = { commandInput = it },
                                    label = { Text("Ask anything or type a photo question...") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                    keyboardActions = KeyboardActions(onSend = {
                                        val cmd = commandInput
                                        commandInput = ""
                                        executeNaturalCommand(cmd)
                                    }),
                                    trailingIcon = {
                                        TextButton(onClick = {
                                            val cmd = commandInput
                                            commandInput = ""
                                            executeNaturalCommand(cmd)
                                        }) {
                                            Text("↵", color = AccentTeal, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            val cmd = commandInput
                                            commandInput = ""
                                            executeNaturalCommand(cmd)
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Send") }
                                    OutlinedButton(onClick = {
                                        onStartVoiceInput { res ->
                                            res.onSuccess { spoken -> executeNaturalCommand(spoken) }
                                                .onFailure { err ->
                                                    commandStatusLabel = "MIC / SPEECH ERROR"
                                                    transcript = transcript + "JARVIS: [VOICE ERROR] ${err.message}"
                                                }
                                        }
                                    }) { Text("Mic") }
                                    OutlinedButton(onClick = {
                                        galleryPickerLauncher.launch("image/*")
                                    }) { Text("Photo") }
                                    OutlinedButton(onClick = {
                                        onRequestCameraPermission { granted ->
                                            if (granted) cameraCaptureLauncher.launch(null)
                                            else transcript = transcript + "JARVIS: Camera permission is needed to snap a photo."
                                        }
                                    }) { Text("Cam") }
                                }
                            }
                        }

                        item {
                            ConsoleCard("Pinned Routines & Quick Actions") {
                                Text("Pinned Routines", color = AccentTeal, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(6.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { executeNaturalCommand("start coding") },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                                    ) { Text("Start Coding", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                    Button(
                                        onClick = {
                                            executeNaturalCommand("Jarvis, laptop ki battery kitni hai?")
                                            executeNaturalCommand("Jarvis, laptop storage status batao")
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                                    ) { Text("Morning Brief", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                    OutlinedButton(
                                        onClick = { executeNaturalCommand("Jarvis, laptop lock kar do") },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                                    ) { Text("Wrap Up", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                }
                                Spacer(Modifier.height(10.dp))
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Favorite Contacts (1-Tap Call)", color = AccentTeal, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                val fetched = withContext(Dispatchers.IO) {
                                                    PhoneAssistantActions.fetchPinnedFavoriteContacts(context)
                                                }
                                                pinnedFavorites = fetched
                                                val map = savedContactAliases.toMutableMap()
                                                for (fav in fetched) {
                                                    val tag = (fav.aliasTag ?: fav.displayName).lowercase()
                                                    map[tag] = fav
                                                    map[fav.displayName.lowercase()] = fav
                                                    val fw = tag.substringBefore(" ").trim()
                                                    if (fw.length >= 3) map[fw] = fav
                                                }
                                                savedContactAliases = map
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                    ) { Text("Sync Contacts", fontSize = 10.5.sp, color = AccentTeal) }
                                }
                                if (pinnedFavorites.isEmpty()) {
                                    Text(
                                        "Grant Contacts permission & tap 'Sync Contacts' to load Mom, Dad, Mannat, Nishu 6 May & harshit pookie 8th oct.",
                                        color = TextSecondary,
                                        fontSize = 11.sp
                                    )
                                } else {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(pinnedFavorites) { fav ->
                                            OutlinedButton(
                                                onClick = {
                                                    val (_, msg) = PhoneAssistantActions.callContact(context, fav.normalizedE164)
                                                    transcript = transcript + "JARVIS: $msg"
                                                    onSpeak("Calling ${fav.aliasTag ?: fav.displayName}")
                                                },
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                            ) {
                                                Text(
                                                    "${fav.aliasTag ?: fav.displayName} (••${fav.lastFour})",
                                                    fontSize = 11.sp,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                    }
                                }
                                if (voiceLaunchTrigger > 0) {
                                    Spacer(Modifier.height(8.dp))
                                    Text("Watch / Tile Voice Launch Active", color = AccentTeal, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(onClick = { executeNaturalCommand("Jarvis, laptop ki battery kitni hai?") }, modifier = Modifier.weight(1f)) {
                                            Text("Laptop Status", fontSize = 11.sp, maxLines = 1)
                                        }
                                        OutlinedButton(onClick = {
                                            val (_, msg) = PhoneAssistantActions.setTimer(context, 25)
                                            transcript = transcript + "JARVIS: $msg"
                                        }, modifier = Modifier.weight(1f)) {
                                            Text("Focus 25m", fontSize = 11.sp, maxLines = 1)
                                        }
                                    }
                                }
                                if (!serviceFailureReason.isNullOrBlank() && serviceStatusLabel != "Connected via LAN" && serviceStatusLabel != "Connected via Tailscale") {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        "$serviceStatusLabel • $serviceFailureReason",
                                        color = WarningAmber,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                val quickRows = listOf(
                                    listOf("WhatsApp" to "open whatsapp", "Gmail" to "open gmail"),
                                    listOf("ChatGPT" to "open chatgpt", "Lock Laptop" to "Jarvis, laptop lock kar do"),
                                    listOf("Laptop Battery" to "Jarvis, laptop ki battery kitni hai?", "Latest PDF" to "Jarvis, Downloads folder mein latest PDF kholo")
                                )
                                quickRows.forEach { row ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        row.forEach { (label, cmd) ->
                                            OutlinedButton(
                                                onClick = { executeNaturalCommand(cmd) },
                                                modifier = Modifier.weight(1f)
                                            ) { Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    MainTab.Control -> {
                        item {
                            ConsoleCard("ChatGPT Prompt Launcher (On Laptop)") {
                                OutlinedTextField(
                                    value = chatGptPromptInput,
                                    onValueChange = { chatGptPromptInput = it },
                                    label = { Text("Prompt to pre-fill in ChatGPT") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    onClick = {
                                        val p = chatGptPromptInput.trim()
                                        chatGptPromptInput = ""
                                        executeNaturalCommand(if (p.isBlank()) "open chatgpt" else "chatgpt open krke uske andr $p likh do")
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Open ChatGPT on Laptop") }
                            }
                        }
                        item {
                            var handoffInput by remember { mutableStateOf("") }
                            var handoffStatus by remember { mutableStateOf("") }
                            ConsoleCard("Handoff (Send Link or Note to Laptop)") {
                                OutlinedTextField(
                                    value = handoffInput,
                                    onValueChange = { handoffInput = it },
                                    label = { Text("Paste https:// link or type a note...") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    enabled = !lockdownActive && handoffInput.isNotBlank(),
                                    onClick = {
                                        val content = handoffInput.trim()
                                        handoffInput = ""
                                        handoffStatus = "Sending to laptop..."
                                        scope.launch {
                                            val req = CommandRequest(UUID.randomUUID().toString(), "handoff.send", mapOf("content" to content, "title" to "Phone Handoff"))
                                            meshClient.sendCommand(req)
                                                .onSuccess { resp -> handoffStatus = resp.message }
                                                .onFailure { err -> handoffStatus = "Failed: ${err.message}" }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Send to Laptop") }
                                if (handoffStatus.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(handoffStatus, color = AccentTeal, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                }
                            }
                        }
                        item {
                            ConsoleCard("Routine Templates (6 Built-In)") {
                                val routineRows = listOf(
                                    listOf(
                                        "Start Coding" to { executeNaturalCommand("start coding") },
                                        "Morning Brief" to { executeNaturalCommand("Jarvis, laptop ki battery kitni hai?"); executeNaturalCommand("Jarvis, laptop storage status batao") }
                                    ),
                                    listOf(
                                        "Meeting Mode" to { executeNaturalCommand("mute laptop"); executeNaturalCommand("open calendar on laptop") },
                                        "Client Follow-up" to { executeNaturalCommand("open gmail on laptop"); executeNaturalCommand("Jarvis, mere laptop par ek document create karo.") }
                                    ),
                                    listOf(
                                        "Send to Laptop" to { executeNaturalCommand("Jarvis, Downloads folder mein latest PDF kholo") },
                                        "Wrap Up" to { executeNaturalCommand("Jarvis, laptop ki battery kitni hai?"); executeNaturalCommand("Jarvis, laptop lock kar do") }
                                    )
                                )
                                routineRows.forEach { row ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        row.forEach { (label, run) ->
                                            OutlinedButton(
                                                onClick = run,
                                                modifier = Modifier.weight(1f)
                                            ) { Text(label, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            ConsoleCard("Web Search on Laptop") {
                                OutlinedTextField(
                                    value = webSearchInput,
                                    onValueChange = { webSearchInput = it },
                                    label = { Text("Search Google on laptop") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    onClick = {
                                        if (webSearchInput.isNotBlank()) {
                                            executeNaturalCommand("search ${webSearchInput.trim()}")
                                            webSearchInput = ""
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Search") }
                            }
                        }
                        item {
                            ConsoleCard("Apps & Web Shortcuts") {
                                val appRows = listOf(
                                    listOf("WhatsApp" to "open whatsapp", "Gmail" to "open gmail", "ChatGPT" to "open chatgpt"),
                                    listOf("YouTube" to "open youtube", "Chrome" to "open chrome", "VS Code" to "open vscode"),
                                    listOf("Notepad" to "open notepad", "Calc" to "open calculator", "Explorer" to "open explorer"),
                                    listOf("Spotify" to "open spotify", "GitHub" to "open github", "Drive" to "open drive")
                                )
                                appRows.forEach { row ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        row.forEach { (label, cmd) ->
                                            OutlinedButton(
                                                onClick = { executeNaturalCommand(cmd) },
                                                modifier = Modifier.weight(1f),
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                                            ) { Text(label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            ConsoleCard("System, Media & Power") {
                                val sysRows = listOf(
                                    listOf("Lock Laptop" to "Jarvis, laptop lock kar do", "Unlock Info" to "laptop unlock krdo"),
                                    listOf("Battery" to "Jarvis, laptop ki battery kitni hai?", "Storage" to "laptop storage status"),
                                    listOf("Play/Pause" to "pause music", "Next" to "next song"),
                                    listOf("Vol +" to "volume up", "Vol -" to "volume down"),
                                    listOf("Mute" to "mute", "Downloads" to "open downloads")
                                )
                                sysRows.forEach { row ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        row.forEach { (label, cmd) ->
                                            Button(onClick = { executeNaturalCommand(cmd) }, modifier = Modifier.weight(1f)) {
                                                Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                                        onClick = { executeNaturalCommand("Jarvis, laptop restart kar do") },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Restart", color = Color.White, fontSize = 12.sp) }
                                    Button(
                                        colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                                        onClick = { executeNaturalCommand("Jarvis, laptop shutdown kar do") },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Shutdown", color = Color.White, fontSize = 12.sp) }
                                }
                            }
                        }
                    }

                    MainTab.Files -> {
                        item {
                            ConsoleCard("Laptop File Explorer (Offline-Capable)") {
                                val snap = offlineFileIndex
                                Text(
                                    text = if (snap != null) {
                                        "Synced ${snap.files.size} allowlisted files • ${snap.capturedAtUtc.take(19)}Z\n${if (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely) "LIVE AUTO-SYNC" else "OFFLINE CACHED INDEX"}"
                                    } else {
                                        "No laptop file index synced yet. Connect to your laptop and tap Sync."
                                    },
                                    color = TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = fileSearchQuery,
                                    onValueChange = { fileSearchQuery = it },
                                    label = { Text("Search laptop files") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(listOf("all", "documents", "downloads", "desktop", "pictures", "notes")) { folder ->
                                        FilterChip(
                                            selected = selectedFolderFilter == folder,
                                            onClick = { selectedFolderFilter = folder },
                                            label = { Text(folder.replaceFirstChar { it.uppercase() }, fontSize = 11.sp) }
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    enabled = !lockdownActive,
                                    onClick = {
                                        scope.launch {
                                            fileTransferStatus = "Syncing allowlisted folders..."
                                            meshClient.syncFileIndex()
                                                .onSuccess { offlineFileIndex = it; fileTransferStatus = "Synced ${it.files.size} files." }
                                                .onFailure { fileTransferStatus = "Sync failed: ${it.message}" }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Sync Index Now") }
                                if (fileTransferStatus.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(fileTransferStatus, color = AccentTeal, fontSize = 12.sp)
                                }
                            }
                        }

                        if (pendingFileRequests.isNotEmpty()) {
                            item {
                                ConsoleCard("Queued for Laptop Wake (${pendingFileRequests.size})") {
                                    pendingFileRequests.forEach { req ->
                                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text(req.fileName, color = TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("${req.folderAlias}/${req.relativePath}", color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                            }
                                            TextButton(onClick = {
                                                vault.removePendingFileRequest(req.id)
                                                pendingFileRequests = vault.loadPendingFileRequests()
                                            }) { Text("Remove", color = DangerRed, fontSize = 11.sp) }
                                        }
                                    }
                                    Button(onClick = {
                                        scope.launch {
                                            var done = 0
                                            for (req in pendingFileRequests) {
                                                meshClient.downloadFileFromLaptop(req.folderAlias, req.relativePath).onSuccess { (name, bytes) ->
                                                    File(context.getExternalFilesDir(null), name).writeBytes(bytes)
                                                    vault.removePendingFileRequest(req.id)
                                                    done++
                                                }
                                            }
                                            pendingFileRequests = vault.loadPendingFileRequests()
                                            fileTransferStatus = "Fulfilled $done queued file(s) with SHA-256 verification."
                                        }
                                    }, modifier = Modifier.fillMaxWidth()) { Text("Fulfill Queued Requests") }
                                }
                            }
                        }

                        val filteredFiles = (offlineFileIndex?.files ?: emptyList()).filter {
                            (selectedFolderFilter == "all" || it.folderAlias.equals(selectedFolderFilter, true)) &&
                                (fileSearchQuery.isBlank() || it.fileName.contains(fileSearchQuery, true))
                        }.take(40)

                        if (filteredFiles.isNotEmpty()) {
                            item {
                                ConsoleCard("Files (${filteredFiles.size})") {
                                    val isOnline = !lockdownActive && (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely)
                                    filteredFiles.forEach { f ->
                                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text(f.fileName, color = TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("[${f.folderAlias}] ${f.sizeBytes / 1024} KB • ${f.lastModifiedUtc.take(16)}", color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp)
                                            }
                                            TextButton(onClick = {
                                                if (isOnline) {
                                                    scope.launch {
                                                        meshClient.downloadFileFromLaptop(f.folderAlias, f.relativePath)
                                                            .onSuccess { (name, bytes) ->
                                                                val out = File(context.getExternalFilesDir(null), name)
                                                                out.writeBytes(bytes)
                                                                fileTransferStatus = "Downloaded '$name' (SHA-256 verified)."
                                                            }
                                                            .onFailure { fileTransferStatus = "Download failed: ${it.message}" }
                                                    }
                                                } else {
                                                    vault.addPendingFileRequest(PendingFileRequest(UUID.randomUUID().toString(), f.folderAlias, f.relativePath, f.fileName, Instant.now().toString()))
                                                    pendingFileRequests = vault.loadPendingFileRequests()
                                                    fileTransferStatus = "Queued '${f.fileName}' for laptop wake."
                                                }
                                            }) { Text(if (isOnline) "Get" else "Queue", color = AccentTeal, fontSize = 12.sp) }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    MainTab.FindMy -> {
                        item {
                            ConsoleCard("This Phone (${vault.localIdentity.deviceName})") {
                                val (pct, chg) = locationEngine.getBatteryInfo()
                                val loc = phoneLocation
                                val isStale = loc != null && isTimestampStale(loc.timestampUtc)
                                Text(
                                    "Battery:  ${pct ?: "?"}% (${if (chg == true) "CHG" else "BAT"})\n" +
                                        "Status:   ${loc?.status ?: (if (locationPaused) LocationStatus.Paused else "Tap Locate")}${if (isStale) " [STALE]" else ""}\n" +
                                        "Coords:   ${loc?.latitude ?: "N/A"}, ${loc?.longitude ?: "N/A"}\n" +
                                        "Updated:  ${loc?.timestampUtc?.take(19) ?: "--"}",
                                    color = TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                                if (locationSyncFeedback.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(locationSyncFeedback, color = WarningAmber, fontSize = 12.sp)
                                }
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        val report = locationEngine.captureCurrentLocation()
                                        phoneLocation = report
                                        if (report.status == LocationStatus.Paused) {
                                            locationSyncFeedback = "Location sharing is paused. Resume in Privacy to share."
                                        } else if (report.status == LocationStatus.PermissionDenied) {
                                            locationSyncFeedback = "Location permission denied. Grant Location permission in Android Settings."
                                        } else {
                                            scope.launch {
                                                meshClient.pushLocationUpdate(report)
                                                    .onSuccess { locationSyncFeedback = "Location synced to laptop." }
                                                    .onFailure { locationSyncFeedback = "Saved locally; sync failed (${it.message})." }
                                            }
                                        }
                                    }, modifier = Modifier.weight(1f)) { Text("Locate & Sync") }
                                    OutlinedButton(onClick = { openMap(context, loc) }) { Text("Map") }
                                    OutlinedButton(onClick = { PhoneRingController.ringOnce(context) }) { Text("Ring") }
                                }
                            }
                        }
                        item {
                            ConsoleCard("Paired Laptop (${pairedLaptop?.deviceName ?: "Unpaired"})") {
                                val loc = laptopLocation
                                val isStale = loc != null && isTimestampStale(loc.timestampUtc)
                                Text(
                                    "Link:     $connectionState\n" +
                                        "Status:   ${loc?.status ?: "Tap Locate Laptop"}${if (isStale) " [STALE]" else ""}\n" +
                                        "Coords:   ${loc?.latitude ?: "N/A"}, ${loc?.longitude ?: "N/A"}\n" +
                                        "Updated:  ${loc?.timestampUtc?.take(19) ?: "--"}",
                                    color = TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        enabled = !lockdownActive,
                                        onClick = {
                                            scope.launch {
                                                meshClient.sendCommand(CommandRequest(UUID.randomUUID().toString(), "location.get"))
                                                    .onSuccess { res ->
                                                        res.dataJson?.let { raw ->
                                                            val o = JSONObject(raw)
                                                            laptopLocation = DeviceLocationReport(
                                                                deviceId = o.optString("DeviceId"),
                                                                deviceName = o.optString("DeviceName"),
                                                                platform = "Windows",
                                                                status = LocationStatus.entries.getOrElse(o.optInt("Status", 3)) { LocationStatus.Unavailable },
                                                                latitude = if (o.isNull("Latitude")) null else o.optDouble("Latitude"),
                                                                longitude = if (o.isNull("Longitude")) null else o.optDouble("Longitude"),
                                                                accuracyMeters = if (o.isNull("AccuracyMeters")) null else o.optDouble("AccuracyMeters"),
                                                                provider = o.optString("Provider"),
                                                                timestampUtc = o.optString("TimestampUtc"),
                                                                batteryPercent = if (o.isNull("BatteryPercent")) null else o.optInt("BatteryPercent"),
                                                                isCharging = if (o.isNull("IsCharging")) null else o.optBoolean("IsCharging"),
                                                                note = o.optString("Note")
                                                            )
                                                        }
                                                    }
                                                    .onFailure { locationSyncFeedback = "Laptop locate failed: ${it.message}" }
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Locate Laptop") }
                                    OutlinedButton(onClick = { openMap(context, loc) }) { Text("Map") }
                                    OutlinedButton(onClick = { executeNaturalCommand("Jarvis, laptop lock kar do") }) { Text("Lock") }
                                }
                            }
                        }
                        item {
                            ConsoleCard("Lost Device Mode") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(checked = lostDeviceMode, onCheckedChange = { enabled ->
                                        lostDeviceMode = enabled
                                        vault.setLostDeviceModeActive(enabled)
                                        if (enabled) {
                                            meshClient.revokeRemoteSessionsForLostMode()
                                            connectionState = ConnectionState.Offline
                                            logEvent("security.lost_device_mode", true, "Revoked active remote sessions.")
                                        }
                                    })
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        if (lostDeviceMode)
                                            "ACTIVE — Remote sessions revoked. You can still view the last known location & timestamp above, open the map, ring/lock locally, or delete history."
                                        else
                                            "Revokes active remote sessions while preserving last known location and timestamp.",
                                        color = if (lostDeviceMode) WarningAmber else TextSecondary,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }

                    MainTab.More -> {
                        item {
                            val permCheck = remember(healthRefreshTick) { JarvisRuntime.checkNotificationPermission(context) }
                            val batteryOk = remember(healthRefreshTick) { JarvisRuntime.isBatteryOptimizationIgnored(context) }
                            ConsoleCard("Background & Lock-Screen Health (OnePlus)") {
                                Text(
                                    "Service Status:  ${if (serviceRunning) "RUNNING (specialUse FGS)" else "STOPPED"}\n" +
                                        "Tunnel State:    $serviceStatusLabel\n" +
                                        "Last Seen:       ${lastConnectedUtc?.take(19) ?: "Never"}\n" +
                                        "Notifications:   ${if (permCheck.allowed) "ALLOWED" else "BLOCKED (${permCheck.reason})"}\n" +
                                        "Battery Opt:     ${if (batteryOk) "UNRESTRICTED (OK)" else "OPTIMIZED (May disconnect when locked)"}" +
                                        if (!serviceFailureReason.isNullOrBlank()) "\nLast Issue:      $serviceFailureReason" else "",
                                    color = TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "OnePlus Recovery Steps:\n" +
                                        "1. Tap 'Battery Unrestricted' → set J.A.R.V.I.S. to Don't Optimize.\n" +
                                        "2. In Recents, tap the 3 dots on J.A.R.V.I.S. → Lock app.\n" +
                                        "3. Keep Notifications & 'Remote Actions & Alerts' channel ON.",
                                    color = TextSecondary,
                                    fontSize = 11.5.sp
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            runCatching { context.startActivity(intent) }
                                                .onFailure {
                                                    runCatching {
                                                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                                    }
                                                }
                                            healthRefreshTick++
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Battery Unrestricted", fontSize = 11.sp, maxLines = 1) }
                                    OutlinedButton(
                                        onClick = {
                                            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            runCatching { context.startActivity(intent) }
                                            healthRefreshTick++
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Notification Settings", fontSize = 11.sp, maxLines = 1) }
                                }
                                Spacer(Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            JarvisConnectionService.start(context, JarvisConnectionService.ACTION_RECONNECT_NOW)
                                            healthRefreshTick++
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Restart Service & Reconnect", fontSize = 11.sp) }
                                    TextButton(onClick = { healthRefreshTick++ }) { Text("Refresh", color = AccentTeal, fontSize = 11.sp) }
                                }
                            }
                        }

                        item {
                            ConsoleCard("Watch Setup: NoiseFit Endeavour Pro") {
                                Text(
                                    "1. Open NoiseFit app → My Device → Endeavour Pro → Notifications & Alerts → App Alerts.\n" +
                                        "2. Enable 'J.A.R.V.I.S.' (and ensure NoiseFit has Android Notification Access).\n" +
                                        "3. Keep Bluetooth in range and Watch DND turned OFF.\n" +
                                        "4. Recommended alerts: Laptop Battery, Build Results, File Received, Reminders.\n" +
                                        "5. Watch Face: NoiseFit → Watch Faces → Custom → Matte Black (#0B1016) + Teal (#55E6C1) accent.",
                                    color = TextSecondary,
                                    fontSize = 11.5.sp
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            val check = JarvisRuntime.checkNotificationPermission(context)
                                            if (!check.allowed) {
                                                watchTestStatus = "[Permission blocked] ${check.reason}"
                                            } else {
                                                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                                                val n = NotificationCompat.Builder(context, JarvisConnectionService.ALERTS_CHANNEL_ID)
                                                    .setContentTitle("J.A.R.V.I.S. Watch Test")
                                                    .setContentText("If your Endeavour Pro vibrated, NoiseFit mirroring is working!")
                                                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                                                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                                                    .setAutoCancel(true)
                                                    .build()
                                                nm.notify(2999, n)
                                                watchTestStatus = "Posted on phone. Check your Endeavour Pro wrist physically."
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Send Test Watch Alert", fontSize = 11.5.sp) }
                                }
                                if (watchTestStatus.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(watchTestStatus, color = AccentTeal, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                }
                                Spacer(Modifier.height(6.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = watchVerifiedOnWrist, onCheckedChange = { watchVerifiedOnWrist = it })
                                    Text(
                                        if (watchVerifiedOnWrist) "Physically verified on Endeavour Pro wrist" else "Confirm after seeing test alert on Endeavour Pro",
                                        color = if (watchVerifiedOnWrist) AccentTeal else TextSecondary,
                                        fontSize = 12.sp
                                    )
                                }
                                if (deliveryTimeline.isNotEmpty()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text("Recent Phone Alerts (${deliveryTimeline.size}):", color = TextPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                    deliveryTimeline.take(4).forEach { rec ->
                                        Text(
                                            "• [${rec.status}] ${rec.title}: ${rec.message.take(48)}",
                                            color = TextSecondary,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.5.sp
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Text("Watch Lower-Button Voice Setup (NoiseFit Endeavour Pro)", color = WarningAmber, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    "1. Tap 'Set Default Assistant' below → select J.A.R.V.I.S. as Digital Assistant App.\n" +
                                        "2. In NoiseFit app → Endeavour Pro → AI Voice / Lower Button → ensure Bluetooth Calling audio is connected.\n" +
                                        "3. Press the Endeavour Pro lower button → J.A.R.V.I.S. wakes & listens automatically for 'Laptop Status', 'Start Focus Timer', 'Start Coding', or any Hinglish command!",
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                                Spacer(Modifier.height(6.dp))
                                Button(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                        }.onFailure {
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Set J.A.R.V.I.S. as Default Digital Assistant", fontSize = 11.5.sp) }
                                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(onClick = { executeNaturalCommand("Jarvis, laptop ki battery kitni hai?") }, modifier = Modifier.weight(1f)) {
                                        Text("Laptop Status", fontSize = 10.5.sp, maxLines = 1)
                                    }
                                    OutlinedButton(onClick = {
                                        val (_, msg) = PhoneAssistantActions.setTimer(context, 25)
                                        watchTestStatus = msg
                                    }, modifier = Modifier.weight(1f)) {
                                        Text("Focus Timer", fontSize = 10.5.sp, maxLines = 1)
                                    }
                                    OutlinedButton(onClick = { executeNaturalCommand("open vscode on laptop") }, modifier = Modifier.weight(1f)) {
                                        Text("Start Coding", fontSize = 10.5.sp, maxLines = 1)
                                    }
                                }
                            }
                        }

                        item {
                            MoreGroupCard(
                                title = "Connectivity & Updates",
                                items = listOf(
                                    "Device Pairing (QR / Manual)" to JarvisScreen.DevicePairing,
                                    "Connections, Tailscale & Signed OTA" to JarvisScreen.ConnectionSettings
                                ),
                                onSelect = { activeSubScreen = it }
                            )
                        }
                        item {
                            MoreGroupCard(
                                title = "Voice & AI",
                                items = listOf(
                                    "Push-to-Talk & Mic Calibration" to JarvisScreen.VoiceEnrolment,
                                    "Local AI Info" to JarvisScreen.AiModelSettings,
                                    "Encrypted Local Memory" to JarvisScreen.MemoryManagement
                                ),
                                onSelect = { activeSubScreen = it }
                            )
                        }
                        item {
                            MoreGroupCard(
                                title = "Privacy & Security",
                                items = listOf(
                                    "Security Centre & Lockdown" to JarvisScreen.SecurityCentre,
                                    "Privacy & Location Pause" to JarvisScreen.PrivacyDashboard,
                                    "Phone Local Controls & Notifications" to JarvisScreen.PhoneControl
                                ),
                                onSelect = { activeSubScreen = it }
                            )
                        }
                        item {
                            MoreGroupCard(
                                title = "Automation & Logs",
                                items = listOf(
                                    "Multi-Action Routines" to JarvisScreen.AutomationRoutines,
                                    "Activity & Security History" to JarvisScreen.ActivityHistory,
                                    "About / Welcome" to JarvisScreen.Welcome
                                ),
                                onSelect = { activeSubScreen = it }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceBridgeCard(
    phoneName: String,
    phoneBattery: Int?,
    laptop: PairedLaptop?,
    allLaptops: List<PairedLaptop>,
    connectionState: ConnectionState,
    lockdownActive: Boolean,
    lastConnectedUtc: String?,
    animatePulse: Boolean,
    onSelectLaptop: (PairedLaptop) -> Unit,
    onPairClick: () -> Unit
) {
    val active = !lockdownActive && (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely)
    val linkBadge = when {
        lockdownActive -> "LOCKDOWN"
        laptop == null -> "UNPAIRED"
        connectionState == ConnectionState.ConnectedLocally -> "LAN ACTIVE"
        connectionState == ConnectionState.ConnectedRemotely -> "TAILSCALE"
        connectionState == ConnectionState.Connecting || connectionState == ConnectionState.Reconnecting -> "LINKING"
        else -> "OFFLINE"
    }
    val linkColor = when {
        lockdownActive -> DangerRed
        active -> AccentTeal
        laptop == null -> TextSecondary
        else -> WarningAmber
    }

    val pulseProgress by if (active && animatePulse) {
        rememberInfiniteTransition(label = "bridge").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1500, easing = LinearEasing)),
            label = "pulse"
        )
    } else {
        remember { mutableStateOf(0.5f) }
    }

    Surface(
        color = CharcoalSurface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, if (active) AccentTeal.copy(alpha = 0.45f) else ConsoleBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .background(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(
                            linkColor.copy(alpha = 0.08f),
                            CharcoalSurface
                        )
                    )
                )
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("DEVICE ECOSYSTEM", color = TextSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                Surface(
                    color = linkColor.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(0.8.dp, linkColor.copy(alpha = 0.5f))
                ) {
                    Text(
                        linkBadge,
                        color = linkColor,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    color = CanvasBlack.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, ConsoleBorder),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(Modifier.padding(11.dp)) {
                        Text("MOBILE", color = TextSecondary, fontSize = 9.5.sp, letterSpacing = 1.sp)
                        Text(phoneName, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(2.dp))
                        Text("BAT ${phoneBattery ?: "--"}%", color = AccentTeal, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(64.dp)) {
                    Canvas(modifier = Modifier.fillMaxWidth().height(20.dp)) {
                        val y = size.height / 2f
                        drawLine(
                            color = linkColor,
                            start = Offset(6f, y),
                            end = Offset(size.width - 6f, y),
                            strokeWidth = if (active) 3.5f else 2f,
                            pathEffect = if (active) null else PathEffect.dashPathEffect(floatArrayOf(7f, 5f))
                        )
                        drawCircle(color = linkColor, radius = 4.5f, center = Offset(6f, y))
                        drawCircle(color = linkColor, radius = 4.5f, center = Offset(size.width - 6f, y))
                        if (active && animatePulse) {
                            val px = 10f + pulseProgress * (size.width - 20f)
                            drawCircle(color = AccentTeal.copy(alpha = 0.25f), radius = 10f, center = Offset(px, y))
                            drawCircle(color = AccentTeal, radius = 5f, center = Offset(px, y))
                        }
                    }
                }

                Surface(
                    color = CanvasBlack.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, if (laptop == null) WarningAmber else ConsoleBorder),
                    modifier = Modifier.weight(1f).clickable(enabled = laptop == null) { onPairClick() }
                ) {
                    Column(Modifier.padding(11.dp)) {
                        Text("LAPTOP", color = TextSecondary, fontSize = 9.5.sp, letterSpacing = 1.sp)
                        Text(laptop?.deviceName ?: "Tap to Pair", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (lastConnectedUtc != null && laptop != null) "SEEN ${lastConnectedUtc.takeLast(8).take(5)}" else (laptop?.lanEndpoint ?: "UNPAIRED"),
                            color = if (laptop != null) TextSecondary else WarningAmber,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Multi-Laptop Fleet Switcher Strip (link 2+ laptops seamlessly!)
            Spacer(Modifier.height(12.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(allLaptops) { itemLaptop ->
                    val isSel = itemLaptop.deviceId == laptop?.deviceId
                    FilterChip(
                        selected = isSel,
                        onClick = { onSelectLaptop(itemLaptop) },
                        label = { Text(itemLaptop.deviceName, fontSize = 11.sp, maxLines = 1) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = AccentTeal.copy(alpha = 0.18f),
                            selectedLabelColor = AccentTeal,
                            containerColor = CanvasBlack,
                            labelColor = TextSecondary
                        )
                    )
                }
                item {
                    AssistChip(
                        onClick = onPairClick,
                        label = { Text("+ Add Laptop", fontSize = 11.sp, color = AccentTeal) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MoreGroupCard(
    title: String,
    items: List<Pair<String, JarvisScreen>>,
    onSelect: (JarvisScreen) -> Unit
) {
    ConsoleCard(title) {
        items.forEachIndexed { idx, (label, screen) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(screen) }
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(label, color = TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text("→", color = AccentTeal, fontSize = 14.sp)
            }
            if (idx < items.lastIndex) {
                HorizontalDivider(color = ConsoleBorder, thickness = 0.7.dp)
            }
        }
    }
}

@Composable
private fun ConsoleCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = CharcoalSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, ConsoleBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(15.dp)) {
            Text(title, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

private fun isTimestampStale(isoUtc: String): Boolean {
    return runCatching {
        Duration.between(Instant.parse(isoUtc), Instant.now()).toMinutes() > 5
    }.getOrDefault(false)
}

private fun openMap(context: Context, loc: DeviceLocationReport?) {
    val lat = loc?.latitude ?: return
    val lon = loc.longitude ?: return
    val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon(${Uri.encode(loc.deviceName)})")
    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
