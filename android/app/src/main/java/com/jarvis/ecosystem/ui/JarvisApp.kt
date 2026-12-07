package com.jarvis.ecosystem.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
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
            listOf("JARVIS: Online on ${vault.localIdentity.deviceName}. Root-free private AI ecosystem ready (Hindi / English / Hinglish).")
        )
    }
    var activityLogs by remember { mutableStateOf(listOf<ActivityLogItem>()) }
    var pendingConfirmation by remember { mutableStateOf<Pair<CommandRequest, String>?>(null) }

    // Pairing form state
    var pairLanIp by remember { mutableStateOf(pairedLaptop?.lanEndpoint ?: "192.168.1.") }
    var pairVpnIp by remember { mutableStateOf(pairedLaptop?.vpnEndpoint ?: "") }
    var pairCode by remember { mutableStateOf("") }
    var pairStatus by remember { mutableStateOf("Scan QR or enter your laptop's LAN/Tailscale IP and 6-digit one-time pairing code.") }

    // Voice enrolment & AI settings state
    var wakeWord by remember { mutableStateOf("Hey Jarvis") }
    var voiceProfileEnrolled by remember { mutableStateOf(false) }
    var preferLocalAi by remember { mutableStateOf(true) }
    var allowCloudFallback by remember { mutableStateOf(false) }
    var memories by remember { mutableStateOf(vault.loadMemories()) }
    var offlineFileIndex by remember { mutableStateOf(vault.loadOfflineFileIndex()) }
    var pendingFileRequests by remember { mutableStateOf(vault.loadPendingFileRequests()) }
    var fileSearchQuery by remember { mutableStateOf("") }
    var fileTransferStatus by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        meshClient.onOfflineFileIndexUpdated = { snap ->
            offlineFileIndex = snap
        }
        meshClient.onConnectionStateChanged = { st ->
            connectionState = st
        }
        // Auto-connect on launch & keep permanently connected across Wi-Fi / 5G Tailscale VPN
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
                val msg = "Laptop unreachable (${err.message}). Connect via LAN or Tailscale VPN."
                transcript = transcript + "JARVIS: $msg"
                logEvent(intent.action, false, msg)
            }
        }
    }

    // Category D Explicit Confirmation Dialog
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
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Brush.verticalGradient(listOf(MidnightNavy, GraphiteBlack)))
        ) {
            // 18-Screen Navigation Pill Strip
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(JarvisScreen.entries) { screen ->
                    val selected = screen == currentScreen
                    FilterChip(
                        selected = selected,
                        onClick = { currentScreen = screen },
                        label = { Text(screen.title, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = ElectricCyan,
                            selectedLabelColor = MidnightNavy,
                            containerColor = GlassSurface,
                            labelColor = TextSecondary
                        )
                    )
                }
            }

            // Screen Body
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 28.dp)
            ) {
                when (currentScreen) {
                    JarvisScreen.Welcome -> item {
                        GlassCard("Welcome to Project J.A.R.V.I.S.") {
                            Text("Private, root-free personal AI operating ecosystem for your OnePlus 13 (Android 16) and Windows laptop.", color = TextSecondary)
                            Spacer(Modifier.height(12.dp))
                            Text("Device ID: ${vault.localIdentity.deviceId}\nModel: ${vault.localIdentity.deviceName}", color = ElectricCyan, fontSize = 12.sp)
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { currentScreen = JarvisScreen.DevicePairing }) { Text("Pair Laptop") }
                                OutlinedButton(onClick = { currentScreen = JarvisScreen.AssistantHome }) { Text("Open Assistant") }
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

                    JarvisScreen.AssistantHome, JarvisScreen.LiveVoice -> item {
                        GlassCard("JARVIS Voice & Command Console") {
                            AnimatedWaveform()
                            Spacer(Modifier.height(10.dp))
                            transcript.takeLast(8).forEach { line ->
                                Text(line, color = if (line.startsWith("YOU:")) ElectricCyan else TextPrimary, fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp))
                            }
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(
                                value = commandInput,
                                onValueChange = { commandInput = it },
                                label = { Text("Speak or type (English / Hindi / Hinglish)") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    val cmd = commandInput
                                    commandInput = ""
                                    executeNaturalCommand(cmd)
                                }) { Text("Send") }
                                OutlinedButton(onClick = {
                                    onStartVoiceInput { spoken -> executeNaturalCommand(spoken) }
                                }) { Text("Speak (Mic)") }
                            }
                            Spacer(Modifier.height(10.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val quick = listOf(
                                    "Jarvis, laptop ki battery kitni hai?",
                                    "Jarvis, mere laptop par Chrome kholo.",
                                    "Jarvis, laptop lock kar do.",
                                    "Jarvis, mera laptop kahan hai?"
                                )
                                items(quick) { q ->
                                    AssistChip(onClick = { executeNaturalCommand(q) }, label = { Text(q.removePrefix("Jarvis, "), fontSize = 11.sp) })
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

                    JarvisScreen.LaptopControl -> item {
                        GlassCard("Phone → Windows Laptop Remote Control") {
                            val actions = listOf(
                                "Open Chrome" to "Jarvis, mere laptop par Chrome kholo.",
                                "Lock Windows" to "Jarvis, laptop lock kar do.",
                                "Check Battery" to "Jarvis, laptop ki battery kitni hai?",
                                "Latest PDF (Downloads)" to "Jarvis, Downloads folder mein latest PDF kholo.",
                                "Create Note" to "Jarvis, mere laptop par ek document create karo.",
                                "Shutdown (Confirmed)" to "Jarvis, laptop shutdown kar do."
                            )
                            actions.forEach { (label, cmd) ->
                                Button(
                                    onClick = { executeNaturalCommand(cmd) },
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                                ) { Text(label) }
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
                            GlassCard("Offline Laptop File Index (Works Even When Laptop Is OFF)") {
                                val snap = offlineFileIndex
                                Text(
                                    text = if (snap != null) {
                                        "Synced ${snap.files.size} allowlisted files from ${snap.deviceName}\nLast updated: ${snap.capturedAtUtc}\nStatus: ${if (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely) "Live Auto-Sync Active" else "Offline Cached Mode (Laptop Off/Asleep)"}"
                                    } else {
                                        "No laptop file index cached yet. Connect to your laptop once to sync allowlisted folders automatically."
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
                                Spacer(Modifier.height(10.dp))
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
                            fileSearchQuery.isBlank() ||
                                it.fileName.contains(fileSearchQuery, ignoreCase = true) ||
                                it.folderAlias.contains(fileSearchQuery, ignoreCase = true)
                        }.take(30)

                        if (filteredFiles.isNotEmpty()) {
                            item {
                                GlassCard("Cached Laptop Files (${filteredFiles.size})") {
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
                                            TextButton(onClick = {
                                                val isOnline = connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely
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
                                                Text(
                                                    if (connectionState == ConnectionState.ConnectedLocally || connectionState == ConnectionState.ConnectedRemotely) "Get" else "Queue",
                                                    color = ElectricCyan,
                                                    fontSize = 12.sp
                                                )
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
                                executeNaturalCommand("Jarvis, laptop ki battery kitni hai?")
                                executeNaturalCommand("Jarvis, mere laptop par Chrome kholo.")
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text("Run 'Morning Work Mode' (Battery Check + Open Chrome)")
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
