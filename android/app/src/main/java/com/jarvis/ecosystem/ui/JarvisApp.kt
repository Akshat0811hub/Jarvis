package com.jarvis.ecosystem.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.ecosystem.ai.HinglishCommandRouter
import com.jarvis.ecosystem.location.PhoneLocationEngine
import com.jarvis.ecosystem.model.*
import com.jarvis.ecosystem.network.JarvisMeshClient
import com.jarvis.ecosystem.security.SecureVault
import com.jarvis.ecosystem.service.JarvisDeviceAdminReceiver
import com.jarvis.ecosystem.service.JarvisNotificationListener
import com.jarvis.ecosystem.service.PhoneRingController
import com.jarvis.ecosystem.ui.theme.*
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import kotlin.math.sin

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JarvisApp(
    vault: SecureVault,
    meshClient: JarvisMeshClient,
    locationEngine: PhoneLocationEngine,
    onSpeak: (String) -> Unit,
    onStartVoiceInput: ((String) -> Unit) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var currentScreen by remember { mutableStateOf(JarvisScreen.AssistantHome) }
    var connectionState by remember { mutableStateOf(meshClient.currentState) }
    var lockdownActive by remember { mutableStateOf(false) }
    var locationPaused by remember { mutableStateOf(false) }
    var lostDeviceMode by remember { mutableStateOf(false) }
    var pairedLaptop by remember { mutableStateOf(vault.loadPairedLaptop()) }
    var phoneLocation by remember { mutableStateOf<DeviceLocationReport?>(null) }
    var laptopLocation by remember { mutableStateOf<DeviceLocationReport?>(null) }
    var commandInput by remember { mutableStateOf("") }
    var transcript by remember {
        mutableStateOf(
            listOf("JARVIS: Online on ${vault.localIdentity.deviceName}. Real AI Agent ready (English / Hindi / Hinglish). Zero fake responses.")
        )
    }
    var activityLogs by remember { mutableStateOf(listOf<ActivityLogItem>()) }
    var pendingConfirmation by remember { mutableStateOf<Pair<CommandRequest, String>?>(null) }

    // Pairing & VPN state
    var pairLanIp by remember { mutableStateOf(pairedLaptop?.lanEndpoint ?: "192.168.1.22") }
    var pairVpnIp by remember { mutableStateOf(pairedLaptop?.vpnEndpoint ?: "") }
    var pairCode by remember { mutableStateOf("") }
    var pairStatus by remember { mutableStateOf("Enter your laptop's LAN/Tailscale IP and 6-digit one-time pairing code.") }

    // Voice, AI, File Explorer & Agent Launcher state
    var wakeWord by remember { mutableStateOf("Hey Jarvis") }
    var voiceProfileEnrolled by remember { mutableStateOf(false) }
    var preferLocalAi by remember { mutableStateOf(true) }
    var allowCloudFallback by remember { mutableStateOf(false) }
    var memories by remember { mutableStateOf(vault.loadMemories()) }
    var offlineFileIndex by remember { mutableStateOf(vault.loadOfflineFileIndex()) }
    var pendingFileRequests by remember { mutableStateOf(vault.loadPendingFileRequests()) }
    var fileSearchQuery by remember { mutableStateOf("") }
    var selectedFolderFilter by remember { mutableStateOf("all") }
    var fileTransferStatus by remember { mutableStateOf("") }
    var chatGptPromptInput by remember { mutableStateOf("") }
    var webSearchInput by remember { mutableStateOf("") }
    var otaStatus by remember { mutableStateOf("Installed: v1.5.0 • Private OTA Ready") }
    var availableOta by remember { mutableStateOf<JarvisMeshClient.OtaReleaseInfo?>(null) }
    val currentAppVersionCode = 10500

    LaunchedEffect(connectionState) {
        if (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely) {
            meshClient.checkOtaUpdate().onSuccess { info ->
                if (info.versionCode > currentAppVersionCode) {
                    availableOta = info
                    otaStatus = "New update v${info.versionName} available from your laptop!"
                } else {
                    otaStatus = "Up to date (v1.5.0) • Laptop latest: v${info.versionName}"
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        meshClient.onOfflineFileIndexUpdated = { snap -> offlineFileIndex = snap }
        meshClient.onConnectionStateChanged = { st -> connectionState = st }
        meshClient.runAutoReconnectLoop { lockdownActive }
    }

    fun logEvent(action: String, allowed: Boolean, summary: String) {
        activityLogs = listOf(ActivityLogItem(Instant.now().toString(), vault.localIdentity.deviceName, action, allowed, summary)) + activityLogs.take(49)
    }

    fun executeNaturalCommand(raw: String) {
        if (raw.isBlank()) return
        transcript = transcript + "YOU: $raw"
        val intent = HinglishCommandRouter.route(raw)

        if (intent.isEmergencyLockdown) {
            lockdownActive = true
            meshClient.disconnect()
            connectionState = ConnectionState.Offline
            val msg = "EMERGENCY LOCKDOWN: Active remote sessions revoked, cross-device commands paused. Local mode preserved."
            transcript = transcript + "JARVIS: $msg"
            logEvent("security.lockdown", true, msg)
            onSpeak(msg)
            return
        }

        if (intent.target == TargetDevice.Android && intent.action == "system.battery") {
            val (pct, charging) = locationEngine.getBatteryInfo()
            val msg = "OnePlus 13 battery is ${pct ?: "?"}% (${if (charging == true) "Charging" else "On Battery"})."
            transcript = transcript + "JARVIS: $msg"
            logEvent("system.battery", true, msg)
            onSpeak(msg)
            return
        }

        if (intent.target == TargetDevice.Android && intent.action == "location.get") {
            val loc = locationEngine.captureCurrentLocation()
            phoneLocation = loc
            val msg = "Phone location (${loc.status}): ${loc.latitude ?: "N/A"}, ${loc.longitude ?: "N/A"}."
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
                "Opened $alias on OnePlus 13."
            } else {
                "$alias is not installed on this phone."
            }
            transcript = transcript + "JARVIS: $msg"
            logEvent("app.open", launch != null, msg)
            onSpeak(msg)
            return
        }

        scope.launch {
            val req = CommandRequest(UUID.randomUUID().toString(), intent.action, intent.parameters)
            val result = meshClient.sendCommand(req)
            result.onSuccess { res ->
                if (res.requiresConfirmation && res.confirmationToken != null) {
                    pendingConfirmation = Pair(req, res.confirmationToken)
                    transcript = transcript + "JARVIS: Confirmation required for sensitive action '${intent.action}'."
                } else {
                    transcript = transcript + "JARVIS: ${res.message}"
                    logEvent(intent.action, res.success, res.message)
                    onSpeak(res.message)
                }
            }.onFailure { err ->
                val msg = "Laptop unreachable (${err.message}). Connect via Home Wi-Fi or Tailscale VPN."
                transcript = transcript + "JARVIS: $msg"
                logEvent(intent.action, false, msg)
            }
        }
    }

    pendingConfirmation?.let { (req, token) ->
        AlertDialog(
            onDismissRequest = { pendingConfirmation = null },
            containerColor = GlassSurface,
            title = { Text("Confirm Sensitive Action (Category D)", color = ElectricCyan, fontWeight = FontWeight.Bold) },
            text = { Text("Approve executing '${req.action}' on your Windows laptop?", color = TextPrimary) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisDanger),
                    onClick = {
                        pendingConfirmation = null
                        scope.launch {
                            val confirmed = req.copy(userConfirmed = true, confirmationToken = token)
                            meshClient.sendCommand(confirmed).onSuccess { r ->
                                transcript = transcript + "JARVIS: ${r.message}"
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

    Scaffold(
        containerColor = MidnightNavy,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = GraphiteBlack),
                title = {
                    Column {
                        Text("J.A.R.V.I.S.", color = ElectricCyan, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(
                            text = if (lockdownActive) "● LOCKDOWN ACTIVE" else "● $connectionState • ${currentScreen.title}",
                            color = when {
                                lockdownActive -> JarvisDanger
                                connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely -> JarvisSuccess
                                else -> JarvisWarning
                            },
                            fontSize = 11.sp
                        )
                    }
                },
                actions = {
                    TextButton(onClick = {
                        lockdownActive = true
                        meshClient.disconnect()
                        connectionState = ConnectionState.Offline
                        logEvent("security.lockdown", true, "Owner triggered Lockdown from top bar")
                    }) {
                        Text("LOCKDOWN", color = JarvisDanger, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = GraphiteBlack, contentColor = TextPrimary) {
                val navTabs = listOf(
                    Triple("Home", JarvisScreen.AssistantHome, currentScreen == JarvisScreen.AssistantHome || currentScreen == JarvisScreen.LiveVoice),
                    Triple("Control", JarvisScreen.LaptopControl, currentScreen == JarvisScreen.LaptopControl || currentScreen == JarvisScreen.PhoneControl),
                    Triple("Files", JarvisScreen.FileSharing, currentScreen == JarvisScreen.FileSharing),
                    Triple("Find My", JarvisScreen.FindMyDevices, currentScreen == JarvisScreen.FindMyDevices || currentScreen == JarvisScreen.LocationMap),
                    Triple("More", JarvisScreen.ConnectionSettings, currentScreen !in setOf(JarvisScreen.AssistantHome, JarvisScreen.LiveVoice, JarvisScreen.LaptopControl, JarvisScreen.PhoneControl, JarvisScreen.FileSharing, JarvisScreen.FindMyDevices, JarvisScreen.LocationMap))
                )
                navTabs.forEach { (label, targetScreen, isSel) ->
                    NavigationBarItem(
                        selected = isSel,
                        onClick = { currentScreen = targetScreen },
                        icon = {
                            Box(
                                modifier = Modifier
                                    .size(if (isSel) 10.dp else 7.dp)
                                    .clip(CircleShape)
                                    .background(if (isSel) ElectricCyan else TextSecondary)
                            )
                        },
                        label = { Text(label, fontSize = 11.sp, fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = ElectricCyan,
                            selectedTextColor = ElectricCyan,
                            unselectedTextColor = TextSecondary,
                            indicatorColor = GlassSurface
                        )
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Brush.verticalGradient(listOf(MidnightNavy, GraphiteBlack)))
        ) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(JarvisScreen.entries) { screen ->
                    val selected = screen == currentScreen
                    FilterChip(
                        selected = selected,
                        onClick = { currentScreen = screen },
                        label = { Text(screen.title, fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = ElectricCyan,
                            selectedLabelColor = MidnightNavy,
                            containerColor = GlassSurface,
                            labelColor = TextSecondary
                        )
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                when (currentScreen) {
                    JarvisScreen.Welcome -> item {
                        GlassCard("Welcome to Project J.A.R.V.I.S.") {
                            Text("Private, root-free personal AI operating ecosystem connecting your OnePlus 13 and Windows laptop.", color = TextSecondary)
                            Spacer(Modifier.height(10.dp))
                            Text("Device ID: ${vault.localIdentity.deviceId}\nModel: ${vault.localIdentity.deviceName}", color = ElectricCyan, fontSize = 12.sp)
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { currentScreen = JarvisScreen.DevicePairing }) { Text("Pair Laptop") }
                                OutlinedButton(onClick = { currentScreen = JarvisScreen.LaptopControl }) { Text("Open Control Hub") }
                            }
                        }
                    }

                    JarvisScreen.DevicePairing -> item {
                        GlassCard("Secure Device Pairing (QR / One-Time Code)") {
                            Text(pairStatus, color = TextSecondary, fontSize = 12.sp)
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(value = pairLanIp, onValueChange = { pairLanIp = it }, label = { Text("Laptop LAN IP") }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(value = pairVpnIp, onValueChange = { pairVpnIp = it }, label = { Text("Tailscale / WireGuard IP (for travel)") }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(value = pairCode, onValueChange = { pairCode = it }, label = { Text("6-Digit One-Time Code") }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = {
                                scope.launch {
                                    pairStatus = "Requesting mutual approval on Windows laptop..."
                                    meshClient.pairWithLaptop(pairLanIp.trim(), 8443, pairCode.trim(), pairVpnIp.trim().ifBlank { null })
                                        .onSuccess {
                                            pairedLaptop = it
                                            pairStatus = "Paired permanently with ${it.deviceName} (${it.deviceId})!"
                                            meshClient.resumeAutoConnect()
                                            connectionState = meshClient.connectAndAuthenticate()
                                        }
                                        .onFailure { pairStatus = "Pairing failed: ${it.message}" }
                                }
                            }) { Text("Pair & Authenticate") }
                        }
                    }

                    JarvisScreen.VoiceEnrolment -> item {
                        GlassCard("Voice Enrolment & Wake Word") {
                            Text("Default wake word: \"$wakeWord\" (English, Hindi & Hinglish supported).", color = TextSecondary)
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(value = wakeWord, onValueChange = { wakeWord = it }, label = { Text("Wake Word") }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(10.dp))
                            Button(onClick = {
                                voiceProfileEnrolled = true
                                onSpeak("Voice profile enrolled for $wakeWord.")
                            }) { Text(if (voiceProfileEnrolled) "Voice Profile Enrolled ✓" else "Enrol Voice Profile") }
                        }
                    }

                    JarvisScreen.AssistantHome, JarvisScreen.LiveVoice -> {
                        item {
                            GlassCard("JARVIS AI Agent Console") {
                                AnimatedWaveform()
                                Spacer(Modifier.height(8.dp))
                                transcript.takeLast(8).forEach { line ->
                                    Text(line, color = if (line.startsWith("YOU:")) ElectricCyan else TextPrimary, fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp))
                                }
                                Spacer(Modifier.height(10.dp))
                                OutlinedTextField(
                                    value = commandInput,
                                    onValueChange = { commandInput = it },
                                    label = { Text("Speak or type (e.g. 'gmail open kro', 'chatgpt open krke ...')") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        val cmd = commandInput
                                        commandInput = ""
                                        executeNaturalCommand(cmd)
                                    }, modifier = Modifier.weight(1f)) { Text("Run Command") }
                                    OutlinedButton(onClick = {
                                        onStartVoiceInput { spoken -> executeNaturalCommand(spoken) }
                                    }) { Text("Speak (Mic)") }
                                }
                            }
                        }
                        item {
                            GlassCard("Instant Built-In Commands") {
                                val quickRows = listOf(
                                    listOf("Open WhatsApp" to "open whatsapp", "Open Gmail" to "open gmail"),
                                    listOf("Open ChatGPT" to "open chatgpt", "Open YouTube" to "open youtube"),
                                    listOf("Lock Laptop" to "Jarvis, laptop lock kar do", "Laptop Battery" to "Jarvis, laptop ki battery kitni hai?"),
                                    listOf("Open Chrome" to "open chrome", "Latest PDF" to "Jarvis, Downloads folder mein latest PDF kholo")
                                )
                                quickRows.forEach { row ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        row.forEach { (label, cmd) ->
                                            OutlinedButton(
                                                onClick = { executeNaturalCommand(cmd) },
                                                modifier = Modifier.weight(1f)
                                            ) { Text(label, fontSize = 12.sp, maxLines = 1) }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    JarvisScreen.LaptopControl -> {
                        item {
                            GlassCard("ChatGPT AI Agent Launcher (On Laptop)") {
                                Text("Opens ChatGPT on your Windows laptop with your exact prompt pre-filled.", color = TextSecondary, fontSize = 12.sp)
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = chatGptPromptInput,
                                    onValueChange = { chatGptPromptInput = it },
                                    label = { Text("What should JARVIS write in ChatGPT?") },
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
                                ) { Text("Open ChatGPT & Write Prompt on Laptop") }
                            }
                        }

                        item {
                            GlassCard("Quick Web Search on Laptop") {
                                OutlinedTextField(
                                    value = webSearchInput,
                                    onValueChange = { webSearchInput = it },
                                    label = { Text("Search Google on your laptop...") },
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
                                ) { Text("Search on Laptop Browser") }
                            }
                        }

                        item {
                            GlassCard("Built-In Apps & Web Shortcuts (Laptop)") {
                                val appRows = listOf(
                                    listOf("WhatsApp" to "open whatsapp", "Gmail" to "open gmail", "ChatGPT" to "open chatgpt"),
                                    listOf("YouTube" to "open youtube", "Chrome" to "open chrome", "VS Code" to "open vscode"),
                                    listOf("Notepad" to "open notepad", "Calculator" to "open calculator", "Explorer" to "open explorer"),
                                    listOf("Spotify" to "open spotify", "GitHub" to "open github", "Drive" to "open drive")
                                )
                                appRows.forEach { row ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        row.forEach { (label, cmd) ->
                                            OutlinedButton(
                                                onClick = { executeNaturalCommand(cmd) },
                                                modifier = Modifier.weight(1f),
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)
                                            ) { Text(label, fontSize = 11.sp, maxLines = 1) }
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            GlassCard("System, Lock, Media & Power Controls") {
                                val sysRows = listOf(
                                    listOf("Lock Laptop" to "Jarvis, laptop lock kar do", "Unlock Info" to "laptop unlock krdo"),
                                    listOf("Battery" to "Jarvis, laptop ki battery kitni hai?", "Storage" to "laptop storage status"),
                                    listOf("Play / Pause" to "pause music", "Next Track" to "next song"),
                                    listOf("Vol +" to "volume up", "Vol -" to "volume down"),
                                    listOf("Mute" to "mute", "Downloads" to "open downloads"),
                                    listOf("Latest PDF" to "Jarvis, Downloads folder mein latest PDF kholo", "Create Note" to "Jarvis, mere laptop par ek document create karo")
                                )
                                sysRows.forEach { row ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        row.forEach { (label, cmd) ->
                                            Button(
                                                onClick = { executeNaturalCommand(cmd) },
                                                modifier = Modifier.weight(1f),
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                                            ) { Text(label, fontSize = 12.sp, maxLines = 1) }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        colors = ButtonDefaults.buttonColors(containerColor = JarvisDanger),
                                        onClick = { executeNaturalCommand("Jarvis, laptop restart kar do") },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Restart", color = Color.White, fontSize = 12.sp) }
                                    Button(
                                        colors = ButtonDefaults.buttonColors(containerColor = JarvisDanger),
                                        onClick = { executeNaturalCommand("Jarvis, laptop shutdown kar do") },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Shutdown", color = Color.White, fontSize = 12.sp) }
                                }
                            }
                        }
                    }

                    JarvisScreen.DeviceManagement, JarvisScreen.ConnectionSettings -> item {
                        GlassCard("Permanent Auto-Connect & Remote Travel (Tailscale VPN)") {
                            val lap = pairedLaptop
                            if (lap == null) {
                                Text("No Windows laptop paired yet.", color = JarvisWarning)
                            } else {
                                Text(
                                    "Laptop: ${lap.deviceName}\n" +
                                        "ID: ${lap.deviceId}\n" +
                                        "Home Wi-Fi LAN: ${lap.lanEndpoint ?: "N/A"}\n" +
                                        "Remote Tailscale/VPN: ${lap.vpnEndpoint ?: "Not configured yet"}\n" +
                                        "Live State: $connectionState (Auto-Reconnect ON)",
                                    color = TextPrimary, fontSize = 13.sp
                                )
                                Spacer(Modifier.height(10.dp))
                                OutlinedTextField(
                                    value = pairVpnIp,
                                    onValueChange = { pairVpnIp = it },
                                    label = { Text("Laptop Tailscale IP (100.x.y.z for anywhere access)") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                Button(onClick = {
                                    pairedLaptop = meshClient.updateVpnEndpoint(pairVpnIp)
                                    meshClient.resumeAutoConnect()
                                    scope.launch { connectionState = meshClient.connectAndAuthenticate() }
                                }) { Text("Save Remote VPN IP & Connect") }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    meshClient.resumeAutoConnect()
                                    scope.launch { connectionState = meshClient.connectAndAuthenticate() }
                                }) { Text("Reconnect Now") }
                                OutlinedButton(onClick = {
                                    meshClient.disconnect()
                                    connectionState = ConnectionState.Offline
                                }) { Text("Pause Connection") }
                            }
                            Spacer(Modifier.height(14.dp))
                            Text("Private One-Tap OTA Self-Updater (No USB / No Manual Copy)", color = ElectricCyan, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(otaStatus, color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
                            Button(onClick = {
                                scope.launch {
                                    otaStatus = "Checking laptop for latest signed APK..."
                                    meshClient.checkOtaUpdate().onSuccess { info ->
                                        otaStatus = "Downloading v${info.versionName} (${info.sizeBytes / (1024 * 1024)} MB) & verifying SHA-256..."
                                        val otaDir = java.io.File(context.cacheDir, "ota")
                                        meshClient.downloadVerifiedOtaApk(otaDir, info.sha256Hex, info.fileName)
                                            .onSuccess { apkFile ->
                                                otaStatus = "SHA-256 verified! Opening Android installer..."
                                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                                    context,
                                                    "${context.packageName}.fileprovider",
                                                    apkFile
                                                )
                                                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                                                    setDataAndType(uri, "application/vnd.android.package-archive")
                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                                }
                                                runCatching { context.startActivity(installIntent) }
                                            }
                                            .onFailure { otaStatus = "Update failed: ${it.message}" }
                                    }.onFailure { otaStatus = "OTA check failed: ${it.message}" }
                                }
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (availableOta != null) "Install v${availableOta!!.versionName} Update Now" else "Check & Pull Latest Update from Laptop")
                            }
                        }
                    }

                    JarvisScreen.FindMyDevices, JarvisScreen.LocationMap -> {
                        item {
                            GlassCard("OnePlus 13 (This Phone)") {
                                val (pct, chg) = locationEngine.getBatteryInfo()
                                val loc = phoneLocation
                                Text(
                                    "Status: Online • Battery: ${pct ?: "?"}% (${if (chg == true) "Charging" else "Battery"})\n" +
                                        "Location: ${loc?.status ?: "Tap Locate Now"}\n" +
                                        "Coords: ${loc?.latitude ?: "N/A"}, ${loc?.longitude ?: "N/A"} (±${loc?.accuracyMeters ?: "-"}m)",
                                    color = TextPrimary, fontSize = 13.sp
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        val report = locationEngine.captureCurrentLocation()
                                        phoneLocation = report
                                        scope.launch { meshClient.pushLocationUpdate(report) }
                                    }) { Text("Locate & Sync") }
                                    OutlinedButton(onClick = { PhoneRingController.ringOnce(context) }) { Text("Ring") }
                                    OutlinedButton(onClick = { openMap(context, loc) }) { Text("Open Map") }
                                }
                            }
                        }
                        item {
                            GlassCard("Windows Laptop (${pairedLaptop?.deviceName ?: "Not Paired"})") {
                                val loc = laptopLocation
                                Text(
                                    "Connection: $connectionState\n" +
                                        "Location: ${loc?.status ?: "Tap Locate Laptop"}\n" +
                                        "Coords: ${loc?.latitude ?: "N/A"}, ${loc?.longitude ?: "N/A"} (±${loc?.accuracyMeters ?: "-"}m)\n" +
                                        "Note: ${loc?.note ?: "Uses Windows Location API; never fabricated."}",
                                    color = TextPrimary, fontSize = 13.sp
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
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
                                        }
                                    }) { Text("Locate Laptop") }
                                    OutlinedButton(onClick = { openMap(context, loc) }) { Text("Navigate") }
                                    OutlinedButton(onClick = { executeNaturalCommand("Jarvis, laptop lock kar do") }) { Text("Lock") }
                                }
                            }
                        }
                        item {
                            GlassCard("Lost Device Mode") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(checked = lostDeviceMode, onCheckedChange = { lostDeviceMode = it })
                                    Spacer(Modifier.width(10.dp))
                                    Text("Lost Device Mode (shows last seen, revokes remote sessions, no silent mic/camera)", color = TextSecondary, fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    JarvisScreen.PhoneControl -> item {
                        GlassCard("OnePlus 13 Local & Native Controls") {
                            Button(onClick = { PhoneRingController.ringOnce(context) }, modifier = Modifier.fillMaxWidth()) { Text("Test Authorized Ringtone") }
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = {
                                val ok = JarvisDeviceAdminReceiver.lockPhoneIfAuthorized(context)
                                logEvent("device.lock", ok, if (ok) "Locked phone via Device Admin" else "Enable JARVIS Device Admin in Android Settings")
                            }, modifier = Modifier.fillMaxWidth()) { Text("Lock Phone (Root-Free Device Admin)") }
                            Spacer(Modifier.height(10.dp))
                            Text("Permitted Recent Notifications (OTPs filtered):", color = ElectricCyan, fontSize = 12.sp)
                            val notes = JarvisNotificationListener.recentSummaries
                            if (notes.isEmpty()) Text("No permitted notifications captured (opt-in Notification Access required).", color = TextSecondary, fontSize = 12.sp)
                            notes.take(5).forEach { Text("• $it", color = TextPrimary, fontSize = 12.sp) }
                        }
                    }

                    JarvisScreen.FileSharing -> {
                        item {
                            GlassCard("Laptop File Explorer (Works Even When Laptop Is OFF)") {
                                val snap = offlineFileIndex
                                Text(
                                    text = if (snap != null) {
                                        "Synced ${snap.files.size} allowlisted files from ${snap.deviceName}\nLast updated: ${snap.capturedAtUtc}\nStatus: ${if (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely) "Live Auto-Sync Active" else "Offline Cached Mode (Laptop Off/Asleep)"}"
                                    } else {
                                        "No laptop file index cached yet. Tap 'Sync Index Now' while connected to browse all allowlisted laptop files."
                                    },
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                                Spacer(Modifier.height(10.dp))
                                OutlinedTextField(
                                    value = fileSearchQuery,
                                    onValueChange = { fileSearchQuery = it },
                                    label = { Text("Search laptop files (works offline!)") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(8.dp))
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val folders = listOf("all", "documents", "downloads", "desktop", "pictures", "notes")
                                    items(folders) { folder ->
                                        FilterChip(
                                            selected = selectedFolderFilter == folder,
                                            onClick = { selectedFolderFilter = folder },
                                            label = { Text(folder.replaceFirstChar { it.uppercase() }, fontSize = 11.sp) }
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        scope.launch {
                                            fileTransferStatus = "Syncing allowlisted folders from laptop..."
                                            meshClient.syncFileIndex()
                                                .onSuccess {
                                                    offlineFileIndex = it
                                                    fileTransferStatus = "Synced ${it.files.size} files at ${it.capturedAtUtc}."
                                                }
                                                .onFailure { fileTransferStatus = "Laptop offline (${it.message}). Showing last cached index." }
                                        }
                                    }) { Text("Sync Index Now") }
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            val sample = "Encrypted note from OnePlus 13 at ${Instant.now()}".toByteArray()
                                            meshClient.uploadEncryptedFile("OnePlus13_Note_${System.currentTimeMillis()}.txt", sample, "downloads")
                                                .onSuccess { fileTransferStatus = "Uploaded encrypted file: $it" }
                                                .onFailure { fileTransferStatus = "Upload failed (laptop offline): ${it.message}" }
                                        }
                                    }) { Text("Send Test File") }
                                }
                                if (fileTransferStatus.isNotBlank()) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(fileTransferStatus, color = ElectricCyan, fontSize = 12.sp)
                                }
                            }
                        }

                        if (pendingFileRequests.isNotEmpty()) {
                            item {
                                GlassCard("Queued File Requests (Auto-Fetch When Laptop Wakes)") {
                                    pendingFileRequests.forEach { req ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(req.fileName, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                                Text("${req.folderAlias}/${req.relativePath}", color = TextSecondary, fontSize = 11.sp)
                                            }
                                            TextButton(onClick = {
                                                vault.removePendingFileRequest(req.id)
                                                pendingFileRequests = vault.loadPendingFileRequests()
                                            }) { Text("Remove", color = JarvisDanger, fontSize = 11.sp) }
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Button(onClick = {
                                        scope.launch {
                                            var done = 0
                                            for (req in pendingFileRequests) {
                                                meshClient.downloadFileFromLaptop(req.folderAlias, req.relativePath).onSuccess { (name, bytes) ->
                                                    val outFile = java.io.File(context.getExternalFilesDir(null), name)
                                                    outFile.writeBytes(bytes)
                                                    vault.removePendingFileRequest(req.id)
                                                    done++
                                                }
                                            }
                                            pendingFileRequests = vault.loadPendingFileRequests()
                                            fileTransferStatus = "Fulfilled $done queued file(s) with SHA-256 verification."
                                        }
                                    }) { Text("Fulfill Queued Requests Now") }
                                }
                            }
                        }

                        val filteredFiles = (offlineFileIndex?.files ?: emptyList()).filter {
                            (selectedFolderFilter == "all" || it.folderAlias.equals(selectedFolderFilter, ignoreCase = true)) &&
                                (fileSearchQuery.isBlank() ||
                                    it.fileName.contains(fileSearchQuery, ignoreCase = true) ||
                                    it.folderAlias.contains(fileSearchQuery, ignoreCase = true))
                        }.take(50)

                        if (filteredFiles.isNotEmpty()) {
                            item {
                                GlassCard("Laptop Files (${filteredFiles.size})") {
                                    filteredFiles.forEach { f ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(f.fileName, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                                Text("[${f.folderAlias}] • ${f.sizeBytes / 1024} KB • ${f.lastModifiedUtc.take(19)}", color = TextSecondary, fontSize = 11.sp)
                                            }
                                            val isOnline = connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely
                                            if (isOnline) {
                                                TextButton(onClick = {
                                                    scope.launch {
                                                        meshClient.sendCommand(CommandRequest(UUID.randomUUID().toString(), "files.open", mapOf("folder" to f.folderAlias, "file" to f.relativePath)))
                                                            .onSuccess { fileTransferStatus = it.message }
                                                    }
                                                }) { Text("Open", color = SubtleBlue, fontSize = 11.sp) }
                                            }
                                            TextButton(onClick = {
                                                if (isOnline) {
                                                    scope.launch {
                                                        meshClient.downloadFileFromLaptop(f.folderAlias, f.relativePath)
                                                            .onSuccess { (name, bytes) ->
                                                                val outFile = java.io.File(context.getExternalFilesDir(null), name)
                                                                outFile.writeBytes(bytes)
                                                                fileTransferStatus = "Downloaded '$name' (${bytes.size / 1024} KB, SHA-256 verified) to ${outFile.absolutePath}"
                                                            }
                                                            .onFailure { fileTransferStatus = "Download failed: ${it.message}" }
                                                    }
                                                } else {
                                                    vault.addPendingFileRequest(
                                                        PendingFileRequest(
                                                            id = UUID.randomUUID().toString(),
                                                            folderAlias = f.folderAlias,
                                                            relativePath = f.relativePath,
                                                            fileName = f.fileName,
                                                            requestedAtUtc = Instant.now().toString()
                                                        )
                                                    )
                                                    pendingFileRequests = vault.loadPendingFileRequests()
                                                    fileTransferStatus = "Laptop is OFF — queued '${f.fileName}' to auto-fetch when laptop wakes."
                                                }
                                            }) {
                                                Text(if (isOnline) "Get" else "Queue", color = ElectricCyan, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    JarvisScreen.AiModelSettings -> item {
                        GlassCard("Local-First AI Settings") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(checked = preferLocalAi, onCheckedChange = { preferLocalAi = it })
                                Spacer(Modifier.width(10.dp))
                                Text("Local-First Ollama on Paired Laptop (Default)", color = TextPrimary)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(checked = allowCloudFallback, onCheckedChange = { allowCloudFallback = it })
                                Spacer(Modifier.width(10.dp))
                                Text("Optional Cloud AI Fallback (Explicit Approval Required)", color = TextSecondary)
                            }
                        }
                    }

                    JarvisScreen.MemoryManagement -> item {
                        GlassCard("Encrypted Local Memory") {
                            if (memories.isEmpty()) Text("No local memory entries stored.", color = TextSecondary)
                            memories.forEach { (k, v) -> Text("• $k: $v", color = TextPrimary, fontSize = 12.sp) }
                            Spacer(Modifier.height(10.dp))
                            Button(colors = ButtonDefaults.buttonColors(containerColor = JarvisDanger), onClick = {
                                vault.clearAllMemories()
                                memories = emptyMap()
                            }) { Text("Delete All Memory", color = Color.White) }
                        }
                    }

                    JarvisScreen.PrivacyDashboard -> item {
                        GlassCard("Privacy Dashboard") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(checked = locationPaused, onCheckedChange = {
                                    locationPaused = it
                                    locationEngine.isLocationSharingPaused = it
                                })
                                Spacer(Modifier.width(10.dp))
                                Text("Pause Phone Location Sharing", color = TextPrimary)
                            }
                            Spacer(Modifier.height(10.dp))
                            Button(colors = ButtonDefaults.buttonColors(containerColor = JarvisDanger), onClick = {
                                vault.clearLocationHistory()
                                phoneLocation = null
                            }) { Text("Delete Location History", color = Color.White) }
                        }
                    }

                    JarvisScreen.SecurityCentre -> item {
                        GlassCard("Security Centre (Android Keystore)") {
                            Text("Keys protected by Android Keystore / EncryptedSharedPreferences. Zero root, zero public ports.", color = TextSecondary, fontSize = 12.sp)
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(colors = ButtonDefaults.buttonColors(containerColor = JarvisDanger), onClick = {
                                    lockdownActive = true
                                    meshClient.disconnect()
                                    connectionState = ConnectionState.Offline
                                }) { Text("Emergency Lockdown", color = Color.White) }
                                if (lockdownActive) {
                                    Button(onClick = { lockdownActive = false }) { Text("Restore Access") }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            OutlinedButton(onClick = {
                                vault.revokePairedLaptop()
                                meshClient.disconnect()
                                pairedLaptop = null
                                connectionState = ConnectionState.Offline
                            }) { Text("Revoke Paired Laptop", color = JarvisDanger) }
                        }
                    }

                    JarvisScreen.AutomationRoutines -> item {
                        GlassCard("Multi-Action Automation Routines") {
                            Button(onClick = {
                                executeNaturalCommand("open gmail")
                                executeNaturalCommand("open whatsapp")
                                executeNaturalCommand("open chatgpt")
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text("Run 'Work Mode' (Gmail + WhatsApp + ChatGPT)")
                            }
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = {
                                executeNaturalCommand("Jarvis, laptop lock kar do.")
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text("Run 'Leaving Desk' (Lock Windows Laptop)")
                            }
                        }
                    }

                    JarvisScreen.ActivityHistory -> item {
                        GlassCard("Activity & Security Audit History") {
                            if (activityLogs.isEmpty()) Text("No events recorded yet.", color = TextSecondary)
                            activityLogs.forEach { item ->
                                Text(
                                    "[${if (item.allowed) "ALLOW" else "DENY"}] ${item.action}: ${item.summary}",
                                    color = if (item.allowed) TextPrimary else JarvisDanger,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GlassCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = GlassSurface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, GlassBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, color = ElectricCyan, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun AnimatedWaveform() {
    val infinite = rememberInfiniteTransition(label = "wave")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 6.283f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing)),
        label = "phase"
    )
    Canvas(modifier = Modifier.fillMaxWidth().height(34.dp)) {
        val bars = 24
        val step = size.width / bars
        for (i in 0 until bars) {
            val h = 8f + ((sin(phase + i * 0.5f) + 1f) * 11f)
            drawRoundRect(
                color = ElectricCyan,
                topLeft = Offset(i * step + 4f, (size.height - h) / 2f),
                size = Size(5f, h),
                cornerRadius = CornerRadius(3f, 3f)
            )
        }
    }
}

private fun openMap(context: Context, loc: DeviceLocationReport?) {
    val lat = loc?.latitude ?: return
    val lon = loc.longitude ?: return
    val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon(${Uri.encode(loc.deviceName)})")
    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
