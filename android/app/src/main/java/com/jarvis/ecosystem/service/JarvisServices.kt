package com.jarvis.ecosystem.service

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jarvis.ecosystem.MainActivity
import com.jarvis.ecosystem.location.PhoneLocationEngine
import com.jarvis.ecosystem.model.CommandRequest
import com.jarvis.ecosystem.model.ConnectionState
import com.jarvis.ecosystem.model.FileIndexSnapshot
import com.jarvis.ecosystem.network.JarvisMeshClient
import com.jarvis.ecosystem.security.SecureVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

data class NotificationDeliveryRecord(
    val alertId: String,
    val title: String,
    val message: String,
    val status: String, // "Posted on phone", "Permission blocked", "Expired", "Failed"
    val timestampUtc: String
)

data class NotificationPermissionCheck(
    val allowed: Boolean,
    val reason: String
)

/**
 * Pure helper mapping notification purpose & category to one of 4 purpose-separated Android channels.
 * Everyday results and tap-to-open actions default to silent; only opt-in urgent/watch alerts vibrate.
 */
object NotificationChannelRouter {
    const val CHANNEL_STATUS = "jarvis_mesh_status"
    const val CHANNEL_RESULTS = "jarvis_everyday_results"
    const val CHANNEL_TAP_ACTIONS = "jarvis_tap_actions"
    const val CHANNEL_URGENT_ALERTS = "jarvis_remote_alerts"

    data class ChannelRoute(val channelId: String, val silent: Boolean, val priority: Int)

    fun route(category: String?, isTapAction: Boolean = false): ChannelRoute {
        if (isTapAction) {
            return ChannelRoute(CHANNEL_TAP_ACTIONS, silent = true, priority = NotificationCompat.PRIORITY_DEFAULT)
        }
        return when (category?.trim()?.lowercase()) {
            "status", "connection", "health" ->
                ChannelRoute(CHANNEL_STATUS, silent = true, priority = NotificationCompat.PRIORITY_MIN)
            "result", "routine", "info", "file", "file_received", "handoff" ->
                ChannelRoute(CHANNEL_RESULTS, silent = true, priority = NotificationCompat.PRIORITY_LOW)
            "urgent", "test", "battery", "build", "reminder", "alert" ->
                ChannelRoute(CHANNEL_URGENT_ALERTS, silent = false, priority = NotificationCompat.PRIORITY_HIGH)
            else ->
                ChannelRoute(CHANNEL_RESULTS, silent = true, priority = NotificationCompat.PRIORITY_LOW)
        }
    }
}

/**
 * Pure helper so notification permission & expiry checks are unit-testable without Android framework mocks.
 */
object NotificationDeliveryPolicy {
    fun evaluate(
        runtimePermissionGranted: Boolean,
        appNotificationsEnabled: Boolean,
        channelEnabled: Boolean,
        expiresAtUtc: String?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Pair<String, String> {
        if (!runtimePermissionGranted) {
            return "Permission blocked" to "Android POST_NOTIFICATIONS runtime permission is denied on phone."
        }
        if (!appNotificationsEnabled) {
            return "Permission blocked" to "App notifications are turned off in Android settings for J.A.R.V.I.S."
        }
        if (!channelEnabled) {
            return "Permission blocked" to "The 'J.A.R.V.I.S. Remote Actions & Alerts' notification channel is muted/disabled."
        }
        if (!expiresAtUtc.isNullOrBlank()) {
            val expMs = runCatching { Instant.parse(expiresAtUtc).toEpochMilli() }.getOrNull()
            if (expMs != null && nowEpochMs > expMs) {
                return "Expired" to "Alert expired at $expiresAtUtc before delivery."
            }
        }
        return "Posted on phone" to "Android accepted and posted the notification on phone (verify watch separately)."
    }
}

/**
 * Process-wide runtime owned by JarvisConnectionService.
 * Compose observes these StateFlows; locking the screen or recreating MainActivity never tears down the tunnel.
 */
object JarvisRuntime {
    @Volatile
    private var initialized = false

    lateinit var vault: SecureVault
        private set
    lateinit var meshClient: JarvisMeshClient
        private set
    lateinit var locationEngine: PhoneLocationEngine
        private set

    private val _connectionState = MutableStateFlow(ConnectionState.Offline)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _statusLabel = MutableStateFlow("Offline")
    val statusLabel: StateFlow<String> = _statusLabel.asStateFlow()

    private val _lastFailureReason = MutableStateFlow<String?>(null)
    val lastFailureReason: StateFlow<String?> = _lastFailureReason.asStateFlow()

    private val _lastSeenUtc = MutableStateFlow<String?>(null)
    val lastSeenUtc: StateFlow<String?> = _lastSeenUtc.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _offlineFileIndex = MutableStateFlow<FileIndexSnapshot?>(null)
    val offlineFileIndex: StateFlow<FileIndexSnapshot?> = _offlineFileIndex.asStateFlow()

    private val _deliveryHistory = MutableStateFlow<List<NotificationDeliveryRecord>>(emptyList())
    val deliveryHistory: StateFlow<List<NotificationDeliveryRecord>> = _deliveryHistory.asStateFlow()

    private val _incomingDrafts = MutableStateFlow<List<CommunicationDraft>>(emptyList())
    val incomingDrafts: StateFlow<List<CommunicationDraft>> = _incomingDrafts.asStateFlow()

    private val _reminders = MutableStateFlow<List<CallbackReminder>>(emptyList())
    val reminders: StateFlow<List<CallbackReminder>> = _reminders.asStateFlow()

    fun upsertDraft(draft: CommunicationDraft) {
        val current = _incomingDrafts.value.filterNot { it.draftId == draft.draftId }
        _incomingDrafts.value = (listOf(draft) + current).take(25)
    }

    fun removeDraft(draftId: String) {
        _incomingDrafts.value = _incomingDrafts.value.filterNot { it.draftId == draftId }
    }

    fun addOrUpdateReminder(reminder: CallbackReminder) {
        val current = _reminders.value.filterNot { it.id == reminder.id }
        _reminders.value = (listOf(reminder) + current).take(30)
    }

    fun markReminderDone(id: String) {
        _reminders.value = _reminders.value.map { if (it.id == id) it.copy(done = true) else it }
    }

    fun snoozeReminder(id: String, addMinutes: Int = 30) {
        val nextDue = System.currentTimeMillis() + addMinutes * 60_000L
        _reminders.value = _reminders.value.map {
            if (it.id == id) it.copy(dueAtEpochMs = nextDue, triggerKind = "Snoozed +${addMinutes}m", deliveredOnce = false)
            else it
        }
    }

    internal fun triggerLaptopReturnRemindersIfAny(onDeliver: (CallbackReminder) -> Unit) {
        val pending = _reminders.value.filter { it.triggerOnLaptopReconnect && !it.deliveredOnce && !it.done }
        if (pending.isEmpty()) return
        _reminders.value = _reminders.value.map {
            if (it.triggerOnLaptopReconnect && !it.deliveredOnce && !it.done) it.copy(deliveredOnce = true)
            else it
        }
        pending.forEach(onDeliver)
    }

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            vault = SecureVault(appCtx)
            meshClient = JarvisMeshClient(vault)
            locationEngine = PhoneLocationEngine(
                appCtx,
                vault.localIdentity.deviceId,
                vault.localIdentity.deviceName,
                vault
            )
            _connectionState.value = meshClient.currentState
            _statusLabel.value = meshClient.displayStatusLabel()
            _lastSeenUtc.value = vault.getLastConnectedUtc()
            _offlineFileIndex.value = vault.loadOfflineFileIndex()
            initialized = true
        }
    }

    internal fun publishState(state: ConnectionState) {
        _connectionState.value = state
        _statusLabel.value = meshClient.displayStatusLabel()
        _lastFailureReason.value = meshClient.lastFailureReason
        _lastSeenUtc.value = vault.getLastConnectedUtc()
    }

    internal fun publishFileIndex(snap: FileIndexSnapshot) {
        _offlineFileIndex.value = snap
    }

    internal fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
    }

    internal fun recordDelivery(record: NotificationDeliveryRecord) {
        _deliveryHistory.value = (listOf(record) + _deliveryHistory.value).take(50)
    }

    fun checkNotificationPermission(context: Context): NotificationPermissionCheck {
        val runtimeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val appEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val channelEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val ch = nm?.getNotificationChannel(JarvisConnectionService.ALERTS_CHANNEL_ID)
            ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
        } else true

        val (status, reason) = NotificationDeliveryPolicy.evaluate(runtimeOk, appEnabled, channelEnabled, null)
        return NotificationPermissionCheck(status == "Posted on phone", reason)
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }
}

/**
 * Service-owned encrypted mesh tunnel, single reconnect loop, network-change observer,
 * and background-capable command handler (works with screen locked whenever Android allows).
 */
class JarvisConnectionService : Service() {
    companion object {
        const val CHANNEL_ID = NotificationChannelRouter.CHANNEL_STATUS
        const val RESULTS_CHANNEL_ID = NotificationChannelRouter.CHANNEL_RESULTS
        const val TAP_ACTION_CHANNEL_ID = NotificationChannelRouter.CHANNEL_TAP_ACTIONS
        const val ALERTS_CHANNEL_ID = NotificationChannelRouter.CHANNEL_URGENT_ALERTS
        const val NOTIF_ID = 1001
        const val BLOCKER_NOTIF_ID = 1002
        const val ACTION_START_OR_SYNC = "com.jarvis.ecosystem.ACTION_START_OR_SYNC"
        const val ACTION_RECONNECT_NOW = "com.jarvis.ecosystem.ACTION_RECONNECT_NOW"

        fun start(context: Context, action: String = ACTION_START_OR_SYNC) {
            val intent = Intent(context.applicationContext, JarvisConnectionService::class.java).apply {
                this.action = action
            }
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val recentAlertIds: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    @Volatile private var lastPostedStatusSignature: String = ""
    @Volatile private var lastBlockerKey: String = ""
    @Volatile private var lastBlockerNotifiedAtMs: Long = 0L
    @Volatile private var lastConnectBriefSentAtMs: Long = 0L
    @Volatile private var lastConnectBriefHash: Int = 0

    override fun onCreate() {
        super.onCreate()
        JarvisRuntime.ensureInitialized(applicationContext)
        createChannels()
        startAsVisibleForeground(JarvisRuntime.meshClient.displayStatusLabel())
        JarvisRuntime.setServiceRunning(true)

        val mesh = JarvisRuntime.meshClient
        mesh.onConnectionStateChanged = { state ->
            JarvisRuntime.publishState(state)
            updateForegroundNotification(mesh.displayStatusLabel(), mesh.lastFailureReason)
            if (state == ConnectionState.ConnectedLocally || state == ConnectionState.ConnectedRemotely) {
                JarvisRuntime.triggerLaptopReturnRemindersIfAny { rem ->
                    postTapActionNotification(
                        "Back at your laptop — Reminder",
                        "${rem.contactName}: ${rem.note}",
                        null
                    )
                }
                // Auto-send Gmail / WhatsApp / Important Inbox Brief on connect (5-min cooldown + dedup)
                serviceScope.launch {
                    kotlinx.coroutines.delay(1500L)
                    val entries = JarvisNotificationListener.capturedEntries.toList()
                    if (entries.isNotEmpty()) {
                        val brief = ConnectBriefFormatter.formatBrief(entries)
                        val now = System.currentTimeMillis()
                        val hash = brief.hashCode()
                        if (brief.isNotBlank() && (hash != lastConnectBriefHash || (now - lastConnectBriefSentAtMs) > 5L * 60L * 1000L)) {
                            lastConnectBriefHash = hash
                            lastConnectBriefSentAtMs = now
                            mesh.sendConnectBriefOverWebSocket(brief, entries.size)
                        }
                    }
                }
            }
        }
        mesh.onOfflineFileIndexUpdated = { snap ->
            JarvisRuntime.publishFileIndex(snap)
        }
        mesh.onIncomingLaptopCommand = { cmd ->
            handleIncomingLaptopCommand(cmd)
        }

        registerNetworkCallback()

        // Single service-owned reconnect loop (AtomicBoolean guarded inside JarvisMeshClient)
        serviceScope.launch {
            mesh.runAutoReconnectLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        JarvisRuntime.ensureInitialized(applicationContext)
        createChannels()
        val label = JarvisRuntime.meshClient.displayStatusLabel()
        startAsVisibleForeground(label)
        JarvisRuntime.setServiceRunning(true)

        if (intent?.action == ACTION_RECONNECT_NOW) {
            JarvisRuntime.meshClient.resumeAutoConnect()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        JarvisRuntime.setServiceRunning(false)
        unregisterNetworkCallback()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startAsVisibleForeground(statusLine: String) {
        val notif = buildStatusNotification(statusLine, JarvisRuntime.meshClient.lastFailureReason)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateForegroundNotification(statusLine: String, detail: String?) {
        val laptopName = JarvisRuntime.vault.loadPairedLaptop()?.deviceName ?: "No laptop paired"
        val body = if (!detail.isNullOrBlank() && statusLine != "Connected via LAN" && statusLine != "Connected via Tailscale") {
            "$statusLine • $detail"
        } else {
            "$statusLine • $laptopName"
        }
        // Only update the single stable silent notification when visible text actually changes
        if (body == lastPostedStatusSignature) return
        lastPostedStatusSignature = body

        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildStatusNotification(statusLine, detail))
        }

        // For persistent issues needing owner input (AuthRequired), post at most once per 15-minute cooldown
        val state = JarvisRuntime.meshClient.currentState
        if (state == ConnectionState.AuthRequired) {
            val now = System.currentTimeMillis()
            val key = "auth_required_${laptopName}"
            if (key != lastBlockerKey || (now - lastBlockerNotifiedAtMs) > 15L * 60L * 1000L) {
                lastBlockerKey = key
                lastBlockerNotifiedAtMs = now
                postTapActionNotification(
                    "J.A.R.V.I.S. needs attention",
                    "Session authentication failed for $laptopName. Tap to reconnect or re-pair.",
                    null
                )
            }
        }
    }

    private fun buildStatusNotification(statusLine: String, detail: String?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val laptopName = JarvisRuntime.vault.loadPairedLaptop()?.deviceName ?: "No laptop paired"
        val body = if (!detail.isNullOrBlank() && statusLine != "Connected via LAN" && statusLine != "Connected via Tailscale") {
            "$statusLine • $detail"
        } else {
            "$statusLine • $laptopName"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. Mesh")
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            // Safe upgrade migration: only create channels if missing so existing user preferences are preserved
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "J.A.R.V.I.S. Connection Status", NotificationManager.IMPORTANCE_MIN).apply {
                        description = "Silent persistent connection indicator between OnePlus and Windows laptop."
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                    }
                )
            }
            if (nm.getNotificationChannel(RESULTS_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(RESULTS_CHANNEL_ID, "J.A.R.V.I.S. Everyday Results", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Silent everyday command confirmations, file transfers, and routine summaries."
                        setSound(null, null)
                        enableVibration(false)
                    }
                )
            }
            if (nm.getNotificationChannel(TAP_ACTION_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(TAP_ACTION_CHANNEL_ID, "J.A.R.V.I.S. Tap-to-Open Actions", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "Silent notifications for actions that need a tap when the phone is locked."
                        setSound(null, null)
                        enableVibration(false)
                    }
                )
            }
            if (nm.getNotificationChannel(ALERTS_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(ALERTS_CHANNEL_ID, "J.A.R.V.I.S. Urgent & Watch Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Opt-in urgent alerts mirrored to NoiseFit Endeavour Pro (battery, builds, reminders, test alerts)."
                        enableVibration(true)
                    }
                )
            }
        }
    }

    private fun registerNetworkCallback() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = cm.getNetworkCapabilities(network)
                    val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                    val onVpnOrCell = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true ||
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                    JarvisRuntime.meshClient.preferVpnRoute = !onWifi && onVpnOrCell
                    JarvisRuntime.meshClient.triggerImmediateReconnect("Network available — reconnecting")
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    val onVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val onCell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    if (onVpn || onWifi || onCell) {
                        JarvisRuntime.meshClient.preferVpnRoute = !onWifi && (onVpn || onCell)
                        JarvisRuntime.meshClient.triggerImmediateReconnect("Network route changed")
                    }
                }

                override fun onLost(network: Network) {
                    JarvisRuntime.meshClient.triggerImmediateReconnect("Network changed — switching route")
                }
            }
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkCallback() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
            networkCallback = null
        }
    }

    private fun isScreenLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked
    }

    private fun handleIncomingLaptopCommand(cmd: CommandRequest) {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis:BgCommand")?.apply {
                setReferenceCounted(false)
                acquire(15_000L) // Short bounded wake-lock while handling locked-screen command
            }
        }.getOrNull()
        try {
            handleIncomingLaptopCommandInner(cmd)
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    private fun handleIncomingLaptopCommandInner(cmd: CommandRequest) {
        val vault = JarvisRuntime.vault
        val mesh = JarvisRuntime.meshClient
        val locationEngine = JarvisRuntime.locationEngine

        if (vault.isLockdownActive()) {
            mesh.sendCommandResponseOverWebSocket(cmd.commandId, false, "Phone is in Emergency Lockdown.")
            return
        }

        when (cmd.action) {
            "system.battery", "system.status" -> {
                val (pct, chg) = locationEngine.getBatteryInfo()
                val lockedNote = if (isScreenLocked()) " [Screen Locked]" else ""
                val msg = "${vault.localIdentity.deviceName} battery is ${pct ?: "?"}% (${if (chg == true) "Charging" else "On Battery"})$lockedNote."
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, msg)
            }

            "device.ring" -> {
                PhoneRingController.ringOnce(applicationContext)
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Ringing ${vault.localIdentity.deviceName}.")
            }

            "device.lock" -> {
                val ok = JarvisDeviceAdminReceiver.lockPhoneIfAuthorized(applicationContext)
                val msg = if (ok) "Locked ${vault.localIdentity.deviceName}." else "Enable J.A.R.V.I.S. Device Admin on phone to allow remote lock."
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
            }

            "location.get" -> serviceScope.launch {
                val loc = locationEngine.captureCurrentLocation()
                mesh.pushLocationUpdate(loc)
                val msg = "Phone location (${loc.status}): ${loc.latitude ?: "N/A"}, ${loc.longitude ?: "N/A"}."
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, loc.latitude != null, msg)
            }

            "notify.summaries" -> {
                val entries = JarvisNotificationListener.capturedEntries.toList()
                val msg = if (entries.isEmpty()) {
                    "No permitted recent Gmail/WhatsApp notifications captured yet. Enable Notification Access for J.A.R.V.I.S. in Android Settings."
                } else {
                    ConnectBriefFormatter.formatBrief(entries)
                }
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, msg)
            }

            "notify.send" -> {
                handleNotifySend(cmd)
            }

            "comm.draft" -> {
                handleIncomingWindowsDraft(cmd)
            }

            "call.answer" -> {
                val (ok, msg) = PhoneAssistantActions.answerIncomingCall(applicationContext)
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
            }

            "call.decline" -> {
                val (ok, msg) = PhoneAssistantActions.declineCall(applicationContext)
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
            }

            "call.place" -> {
                val (ok, msg) = PhoneAssistantActions.callContact(applicationContext, cmd.parameters["target"] ?: "")
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
            }

            "message.send" -> {
                val recipient = cmd.parameters["recipient"] ?: ""
                val text = cmd.parameters["message"] ?: ""
                val whatsapp = cmd.parameters["whatsapp"] == "true"
                if (isScreenLocked()) {
                    postTapActionNotification("Message $recipient", text.ifBlank { "Tap to open composer on phone" }, null)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Phone is locked — posted notification to message $recipient when unlocked.")
                } else {
                    val (ok, msg) = PhoneAssistantActions.sendMessage(applicationContext, recipient, text, whatsapp)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                }
            }

            "youtube.play" -> {
                val query = cmd.parameters["query"] ?: ""
                if (isScreenLocked()) {
                    postTapActionNotification("Play on YouTube", "Tap to play '$query'", null)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Phone is locked — posted tap-to-play notification for '$query'.")
                } else {
                    val (ok, msg) = PhoneAssistantActions.playOnYouTube(applicationContext, query)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                }
            }

            "maps.route" -> {
                val dest = cmd.parameters["destination"] ?: ""
                if (isScreenLocked()) {
                    postTapActionNotification("Navigate to $dest", "Tap to start Maps navigation", null)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Phone is locked — posted tap-to-navigate notification for '$dest'.")
                } else {
                    val (ok, msg) = PhoneAssistantActions.navigateTo(applicationContext, dest)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                }
            }

            "calendar.create" -> {
                val title = cmd.parameters["title"] ?: "Blocked Time"
                if (isScreenLocked()) {
                    postTapActionNotification("Add Calendar Event", "Tap to add '$title'", null)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Phone is locked — posted notification to add '$title'.")
                } else {
                    val (ok, msg) = PhoneAssistantActions.createCalendarEvent(applicationContext, title)
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                }
            }

            "app.open" -> {
                val alias = cmd.parameters["app"]?.lowercase()?.trim() ?: ""
                val candidates = when (alias) {
                    "whatsapp" -> listOf("com.whatsapp", "com.whatsapp.w4b")
                    "youtube" -> listOf("com.google.android.youtube")
                    "instagram" -> listOf("com.instagram.android")
                    "chrome" -> listOf("com.android.chrome")
                    "maps" -> listOf("com.google.android.apps.maps")
                    "gmail" -> listOf("com.google.android.gm")
                    "telegram" -> listOf("org.telegram.messenger")
                    "spotify" -> listOf("com.spotify.music")
                    "settings" -> listOf("com.android.settings")
                    else -> emptyList()
                }
                val launch = candidates.firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val pi = PendingIntent.getActivity(
                        this,
                        alias.hashCode(),
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    if (isScreenLocked()) {
                        postTapActionNotification("J.A.R.V.I.S. Open $alias", "Phone is locked — tap after unlocking to open $alias", pi)
                        mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Phone is locked — posted tap-to-open notification for $alias.")
                    } else {
                        runCatching { startActivity(launch) }
                        postTapActionNotification("J.A.R.V.I.S. Opening $alias", "Tap here if Android kept $alias in background", pi)
                        mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Opened $alias on ${vault.localIdentity.deviceName}.")
                    }
                } else {
                    mesh.sendCommandResponseOverWebSocket(cmd.commandId, false, "'$alias' is not installed on ${vault.localIdentity.deviceName}.")
                }
            }

            else -> {
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, false, "Phone does not support action '${cmd.action}'.")
            }
        }
    }

    private fun handleIncomingWindowsDraft(cmd: CommandRequest) {
        val mesh = JarvisRuntime.meshClient
        val draftId = cmd.parameters["draftId"]?.ifBlank { null } ?: cmd.commandId
        val recipientQuery = cmd.parameters["recipient"]?.trim().orEmpty()
        val explicitPhone = cmd.parameters["phone"]?.trim().orEmpty()
        val body = cmd.parameters["message"]?.trim().orEmpty()
        val appStr = cmd.parameters["app"]?.trim().orEmpty()
        val toneStr = cmd.parameters["tone"]?.trim().orEmpty()
        val expiresAtUtc = cmd.parameters["expiresAtUtc"]

        if (!expiresAtUtc.isNullOrBlank()) {
            val expMs = runCatching { Instant.parse(expiresAtUtc).toEpochMilli() }.getOrNull()
            if (expMs != null && System.currentTimeMillis() > expMs) {
                mesh.sendCommandResponseOverWebSocket(cmd.commandId, false, "[Expired] Draft '$draftId' expired before arrival.")
                return
            }
        }

        val appChoice = when (appStr.lowercase()) {
            "whatsapp business", "wa business" -> MessageAppChoice.WhatsAppBusiness
            "sms" -> MessageAppChoice.SMS
            else -> MessageAppChoice.WhatsApp
        }
        val toneChoice = if (toneStr.equals("work", ignoreCase = true)) DraftTone.Work else DraftTone.Personal

        val lookupTarget = explicitPhone.ifBlank { recipientQuery }
        val candidates = PhoneAssistantActions.resolveContactCandidates(applicationContext, lookupTarget)
        val selected = candidates.singleOrNull()
        val norm = if (selected != null) {
            SmartPhoneNumberNormalizer.normalize(selected.normalizedE164)
        } else if (explicitPhone.isNotBlank()) {
            SmartPhoneNumberNormalizer.normalize(explicitPhone)
        } else null

        val draft = CommunicationDraft(
            draftId = draftId,
            recipientName = selected?.displayName ?: recipientQuery.ifBlank { "Choose contact" },
            recipientNumberE164 = norm?.normalizedE164 ?: "",
            lastFour = norm?.lastFour ?: "",
            app = appChoice,
            tone = toneChoice,
            body = body,
            status = "Draft ready",
            sourceDevice = "Windows Reply Desk",
            expiresAtUtc = expiresAtUtc,
            needsCountryCode = norm?.needsCountryCodeConfirmation == true
        )
        JarvisRuntime.upsertDraft(draft)

        if (!isScreenLocked() && selected != null && !draft.needsCountryCode) {
            val (st, msg) = PhoneAssistantActions.openMessageDraft(applicationContext, draft)
            JarvisRuntime.upsertDraft(draft.copy(status = st))
            mesh.sendCommandResponseOverWebSocket(cmd.commandId, st == "Opened on phone", "[$st] $msg")
            return
        }

        // Screen is locked or contact needs confirmation -> post ONE discreet Open Draft notification
        // with VISIBILITY_PRIVATE so sensitive message text stays hidden on lock screen & wrist!
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            draftId.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val publicNotif = NotificationCompat.Builder(this, TAP_ACTION_CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. Draft Ready")
            .setContentText("Unlock phone to review and open draft.")
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setSilent(true)
            .build()
        val privateNotif = NotificationCompat.Builder(this, TAP_ACTION_CHANNEL_ID)
            .setContentTitle("Open ${appChoice.label} draft for ${draft.recipientName}")
            .setContentText("Tap to review draft in J.A.R.V.I.S.")
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotif)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        val perm = JarvisRuntime.checkNotificationPermission(this)
        if (perm.allowed) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(4000 + (draftId.hashCode() and 0x0FFF), privateNotif)
            mesh.sendCommandResponseOverWebSocket(
                cmd.commandId,
                true,
                "[Draft ready] Discreet 'Open draft' notification posted on locked phone for ${draft.recipientName}."
            )
        } else {
            mesh.sendCommandResponseOverWebSocket(
                cmd.commandId,
                false,
                "[Permission blocked] Saved draft on phone, but Android notification permission is blocked."
            )
        }
    }

    private fun handleNotifySend(cmd: CommandRequest) {
        val vault = JarvisRuntime.vault
        val mesh = JarvisRuntime.meshClient
        val alertId = cmd.parameters["alertId"]?.ifBlank { null } ?: cmd.commandId
        val title = cmd.parameters["title"]?.ifBlank { null } ?: "J.A.R.V.I.S. Laptop"
        val msg = cmd.parameters["message"] ?: ""
        val expiresAtUtc = cmd.parameters["expiresAtUtc"]

        // Deduplicate by stable alertId so retries never spam phone or watch
        if (!recentAlertIds.add(alertId)) {
            val data = JSONObject().apply {
                put("alertId", alertId)
                put("deliveryStatus", "Posted on phone")
                put("duplicate", true)
                put("postedAtUtc", Instant.now().toString())
            }.toString()
            mesh.sendCommandResponseOverWebSocket(cmd.commandId, true, "Posted on phone (deduplicated alert $alertId).", data)
            return
        }
        while (recentAlertIds.size > 100) {
            recentAlertIds.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
        }

        val category = cmd.parameters["category"]
        val route = NotificationChannelRouter.route(category, isTapAction = false)

        val runtimeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val appEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val channelEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = nm?.getNotificationChannel(route.channelId)
            ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
        } else true

        val (status, reason) = NotificationDeliveryPolicy.evaluate(runtimeOk, appEnabled, channelEnabled, expiresAtUtc)
        val nowIso = Instant.now().toString()

        if (status != "Posted on phone") {
            JarvisRuntime.recordDelivery(NotificationDeliveryRecord(alertId, title, msg, status, nowIso))
            val data = JSONObject().apply {
                put("alertId", alertId)
                put("deliveryStatus", status)
                put("reason", reason)
                put("timestampUtc", nowIso)
            }.toString()
            mesh.sendCommandResponseOverWebSocket(cmd.commandId, false, "[$status] $reason", data)
            return
        }

        try {
            createChannels()
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this,
                alertId.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, route.channelId)
                .setContentTitle(title)
                .setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setPriority(route.priority)
                .setSilent(route.silent)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()

            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Stable notification ID derived from alertId prevents duplicate notifications
            val stableNotifId = 2000 + (alertId.hashCode() and 0x0FFF)
            nm.notify(stableNotifId, notif)

            JarvisRuntime.recordDelivery(NotificationDeliveryRecord(alertId, title, msg, "Posted on phone", nowIso))
            val data = JSONObject().apply {
                put("alertId", alertId)
                put("deliveryStatus", "Posted on phone")
                put("notificationId", stableNotifId)
                put("postedAtUtc", nowIso)
            }.toString()
            mesh.sendCommandResponseOverWebSocket(
                cmd.commandId,
                true,
                "Posted on phone (${vault.localIdentity.deviceName}). Check NoiseFit Endeavour Pro for wrist mirror.",
                data
            )
        } catch (e: Exception) {
            JarvisRuntime.recordDelivery(NotificationDeliveryRecord(alertId, title, msg, "Failed", nowIso))
            val data = JSONObject().apply {
                put("alertId", alertId)
                put("deliveryStatus", "Failed")
                put("reason", e.message ?: "Unknown notification error")
            }.toString()
            mesh.sendCommandResponseOverWebSocket(cmd.commandId, false, "[Failed] ${e.message}", data)
        }
    }

    private fun postTapActionNotification(title: String, body: String, pi: PendingIntent?) {
        val perm = JarvisRuntime.checkNotificationPermission(this)
        if (!perm.allowed) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(this, TAP_ACTION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
        if (pi != null) builder.setContentIntent(pi)
        nm.notify(3000 + (title.hashCode() and 0x0FFF), builder.build())
    }
}

/**
 * Restores JarvisConnectionService after reboot or OTA update when permitted by Android.
 */
class JarvisBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            JarvisRuntime.ensureInitialized(context)
            if (JarvisRuntime.vault.loadPairedLaptop() != null && !JarvisRuntime.vault.isLockdownActive()) {
                JarvisConnectionService.start(context)
            }
        }
    }
}

/**
 * Root-free Device Admin receiver allowing authorized Lock Phone action when explicitly enabled by the user.
 */
class JarvisDeviceAdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun lockPhoneIfAuthorized(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val comp = ComponentName(context, JarvisDeviceAdminReceiver::class.java)
            return if (dpm.isAdminActive(comp)) {
                dpm.lockNow()
                true
            } else {
                false
            }
        }
    }
}

data class CapturedNotificationEntry(
    val group: String, // "Gmail", "WhatsApp", "Messages", "Other"
    val appLabel: String,
    val title: String,
    val text: String,
    val timestampUtc: String
)

/**
 * Pure, unit-testable formatter for the Auto-Connect Inbox Brief (Gmail, WhatsApp, Messages, Other).
 * Strictly filters out OTPs, verification codes, passwords, CVV, and banking PINs.
 */
object ConnectBriefFormatter {
    fun isSensitive(title: String, text: String): Boolean {
        val combined = "$title $text".lowercase()
        val blocked = listOf("otp", "one time password", "verification code", "password", "passcode", "cvv", "mpin", "upi pin", "auth code")
        return blocked.any { combined.contains(it) }
    }

    fun classifyGroup(packageName: String): Pair<String, String> {
        val pkg = packageName.lowercase()
        return when {
            pkg == "com.google.android.gm" -> "Gmail" to "Gmail"
            pkg.contains("outlook") || pkg.contains("mail") -> "Gmail" to "Email"
            pkg == "com.whatsapp" -> "WhatsApp" to "WhatsApp"
            pkg == "com.whatsapp.w4b" -> "WhatsApp" to "WA Business"
            pkg.contains("messaging") || pkg.contains("telegram") || pkg.contains("mms") -> "Messages" to "Messages"
            else -> "Other" to packageName.substringAfterLast('.')
        }
    }

    fun formatBrief(entries: List<CapturedNotificationEntry>, maxPerGroup: Int = 4): String {
        if (entries.isEmpty()) return ""
        val order = listOf("Gmail", "WhatsApp", "Messages", "Other")
        val grouped = entries.groupBy { it.group }
        val sb = StringBuilder()
        sb.append("Inbox Brief (${entries.size} recent update(s)):\n")
        for (grp in order) {
            val items = grouped[grp].orEmpty().take(maxPerGroup)
            if (items.isEmpty()) continue
            sb.append("\n$grp (${grouped[grp]?.size ?: items.size}):\n")
            for (item in items) {
                val snippet = item.text.take(90)
                sb.append("• ${item.title}")
                if (snippet.isNotBlank()) sb.append(" — $snippet")
                sb.append("\n")
            }
        }
        return sb.toString().trim()
    }
}

/**
 * Opt-in NotificationListenerService storing recent non-sensitive Gmail, WhatsApp, and important
 * notification summaries in memory for on-connect briefs & voice queries.
 */
class JarvisNotificationListener : NotificationListenerService() {
    companion object {
        val recentSummaries = CopyOnWriteArrayList<String>()
        val capturedEntries = CopyOnWriteArrayList<CapturedNotificationEntry>()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == applicationContext.packageName) return
        val extras = sbn.notification.extras
        val title = extras.getString("android.title")?.trim() ?: return
        val text = extras.getCharSequence("android.text")?.toString()?.trim() ?: ""
        if (title.isBlank() || ConnectBriefFormatter.isSensitive(title, text)) {
            return
        }
        val (group, appLabel) = ConnectBriefFormatter.classifyGroup(sbn.packageName)
        val entry = CapturedNotificationEntry(group, appLabel, title, text.take(120), Instant.now().toString())
        capturedEntries.add(0, entry)
        while (capturedEntries.size > 30) {
            capturedEntries.removeAt(capturedEntries.size - 1)
        }

        val summary = "$appLabel: $title — ${text.take(80)}"
        recentSummaries.add(0, summary)
        while (recentSummaries.size > 20) {
            recentSummaries.removeAt(recentSummaries.size - 1)
        }
    }
}

object PhoneRingController {
    fun ringOnce(context: Context, durationMs: Long = 6000L) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val ringtone = RingtoneManager.getRingtone(context, uri)
            ringtone?.play()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { ringtone?.stop() }
            }, durationMs)
        } catch (_: Exception) { }
    }
}
