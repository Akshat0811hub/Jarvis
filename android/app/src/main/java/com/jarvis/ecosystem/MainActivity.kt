package com.jarvis.ecosystem

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.jarvis.ecosystem.location.PhoneLocationEngine
import com.jarvis.ecosystem.network.JarvisMeshClient
import com.jarvis.ecosystem.security.SecureVault
import com.jarvis.ecosystem.service.JarvisConnectionService
import com.jarvis.ecosystem.service.JarvisDeviceAdminReceiver
import com.jarvis.ecosystem.service.JarvisNotificationListener
import com.jarvis.ecosystem.service.PhoneAssistantActions
import com.jarvis.ecosystem.service.PhoneRingController
import com.jarvis.ecosystem.ui.JarvisApp
import com.jarvis.ecosystem.ui.theme.JarvisTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.Locale
import kotlin.math.sqrt

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {

    private lateinit var vault: SecureVault
    private lateinit var meshClient: JarvisMeshClient
    private lateinit var locationEngine: PhoneLocationEngine
    private var tts: TextToSpeech? = null

    private var pendingVoiceResult: ((Result<String>) -> Unit)? = null
    private var pendingOwnerAuthCallback: ((Boolean) -> Unit)? = null
    private var pendingCameraPermissionCallback: ((Boolean) -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingCameraPermissionCallback?.invoke(granted)
        pendingCameraPermissionCallback = null
    }

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = pendingVoiceResult
        pendingVoiceResult = null
        if (result.resultCode == RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                cb?.invoke(Result.success(spoken))
            } else {
                cb?.invoke(Result.failure(IllegalStateException("No speech detected. Try speaking closer to the microphone.")))
            }
        } else {
            cb?.invoke(Result.failure(IllegalStateException("Voice input cancelled or speech recognition service unavailable.")))
        }
    }

    private val ownerCredentialLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val verified = result.resultCode == RESULT_OK
        pendingOwnerAuthCallback?.invoke(verified)
        pendingOwnerAuthCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        vault = SecureVault(applicationContext)
        meshClient = JarvisMeshClient(vault)
        locationEngine = PhoneLocationEngine(applicationContext, vault.localIdentity.deviceId, vault.localIdentity.deviceName, vault)
        tts = TextToSpeech(this, this)

        meshClient.onIncomingLaptopCommand = { cmd ->
            if (!vault.isLockdownActive()) {
                when (cmd.action) {
                    "system.battery", "system.status" -> {
                        val (pct, chg) = locationEngine.getBatteryInfo()
                        val msg = "${vault.localIdentity.deviceName} battery is ${pct ?: "?"}% (${if (chg == true) "Charging" else "On Battery"})."
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, true, msg)
                    }
                    "device.ring" -> {
                        PhoneRingController.ringOnce(applicationContext)
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, true, "Ringing ${vault.localIdentity.deviceName}.")
                    }
                    "device.lock" -> {
                        val ok = JarvisDeviceAdminReceiver.lockPhoneIfAuthorized(applicationContext)
                        val msg = if (ok) "Locked ${vault.localIdentity.deviceName}." else "Enable J.A.R.V.I.S. Device Admin on phone to allow remote lock."
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                    }
                    "location.get" -> lifecycleScope.launch {
                        val loc = locationEngine.captureCurrentLocation()
                        meshClient.pushLocationUpdate(loc)
                        val msg = "Phone location (${loc.status}): ${loc.latitude ?: "N/A"}, ${loc.longitude ?: "N/A"}."
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, loc.latitude != null, msg)
                    }
                    "notify.summaries" -> {
                        val notes = JarvisNotificationListener.recentSummaries.take(5)
                        val msg = if (notes.isEmpty()) "No permitted recent notifications on phone." else "Recent phone notifications:\n" + notes.joinToString("\n• ", prefix = "• ")
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, true, msg)
                    }
                    "call.answer" -> {
                        val (ok, msg) = PhoneAssistantActions.answerIncomingCall(applicationContext)
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                    }
                    "call.decline" -> {
                        val (ok, msg) = PhoneAssistantActions.declineCall(applicationContext)
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                    }
                    "call.place" -> {
                        val (ok, msg) = PhoneAssistantActions.callContact(applicationContext, cmd.parameters["target"] ?: "")
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                    }
                    "message.send" -> {
                        val (ok, msg) = PhoneAssistantActions.sendMessage(
                            applicationContext,
                            cmd.parameters["recipient"] ?: "",
                            cmd.parameters["message"] ?: "",
                            cmd.parameters["whatsapp"] == "true"
                        )
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                    }
                    "youtube.play" -> {
                        val (ok, msg) = PhoneAssistantActions.playOnYouTube(applicationContext, cmd.parameters["query"] ?: "")
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                    }
                    "maps.route" -> {
                        val (ok, msg) = PhoneAssistantActions.navigateTo(applicationContext, cmd.parameters["destination"] ?: "")
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
                    }
                    "calendar.create" -> {
                        val (ok, msg) = PhoneAssistantActions.createCalendarEvent(applicationContext, cmd.parameters["title"] ?: "Blocked Time")
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, ok, msg)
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
                        runOnUiThread {
                            val launch = candidates.firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
                            if (launch != null) {
                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { startActivity(launch) }
                                val pi = android.app.PendingIntent.getActivity(
                                    this,
                                    alias.hashCode(),
                                    launch,
                                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                                )
                                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                                val notif = NotificationCompat.Builder(this, JarvisConnectionService.ALERTS_CHANNEL_ID)
                                    .setContentTitle("J.A.R.V.I.S. Opening $alias")
                                    .setContentText("Tap here if Android kept $alias in background")
                                    .setSmallIcon(android.R.drawable.ic_media_play)
                                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                                    .setContentIntent(pi)
                                    .setAutoCancel(true)
                                    .build()
                                nm.notify(alias.hashCode(), notif)
                                meshClient.sendCommandResponseOverWebSocket(cmd.commandId, true, "Opened $alias on ${vault.localIdentity.deviceName}.")
                            } else {
                                meshClient.sendCommandResponseOverWebSocket(cmd.commandId, false, "'$alias' is not installed on ${vault.localIdentity.deviceName}.")
                            }
                        }
                    }
                    "notify.send" -> {
                        val title = cmd.parameters["title"] ?: "J.A.R.V.I.S. Laptop"
                        val msg = cmd.parameters["message"] ?: ""
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        val notif = NotificationCompat.Builder(this, JarvisConnectionService.ALERTS_CHANNEL_ID)
                            .setContentTitle(title)
                            .setContentText(msg)
                            .setSmallIcon(android.R.drawable.ic_dialog_info)
                            .setPriority(NotificationCompat.PRIORITY_HIGH)
                            .setAutoCancel(true)
                            .build()
                        nm.notify((System.currentTimeMillis() % 10000).toInt(), notif)
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, true, "Notification delivered to ${vault.localIdentity.deviceName}.")
                    }
                    else -> {
                        meshClient.sendCommandResponseOverWebSocket(cmd.commandId, false, "Phone does not support action '${cmd.action}'.")
                    }
                }
            }
        }

        requestCorePermissions()
        startVisibleForegroundService()

        setContent {
            JarvisTheme {
                JarvisApp(
                    vault = vault,
                    meshClient = meshClient,
                    locationEngine = locationEngine,
                    onSpeak = { text ->
                        if (vault.isSpeakResponsesEnabled()) {
                            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-tts")
                        }
                    },
                    onStartVoiceInput = { cb -> launchSpeechRecognition(cb) },
                    onVerifyLocalOwner = { reason, cb -> launchOsOwnerVerification(reason, cb) },
                    onRequestCameraPermission = { cb -> requestCameraPermission(cb) },
                    onRunOnDeviceMicCalibration = { cb -> runOnDeviceMicCalibration(cb) }
                )
            }
        }
    }

    private fun requestCorePermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun requestCameraPermission(cb: (Boolean) -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            cb(true)
        } else {
            pendingCameraPermissionCallback = cb
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startVisibleForegroundService() {
        runCatching {
            val svc = Intent(this, JarvisConnectionService::class.java)
            ContextCompat.startForegroundService(this, svc)
        }
    }

    private fun launchSpeechRecognition(callback: (Result<String>) -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            callback(Result.failure(SecurityException("Microphone permission required. Grant Microphone access and tap Mic again.")))
            return
        }
        pendingVoiceResult = callback
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to J.A.R.V.I.S. (English / Hindi / Hinglish)")
        }
        try {
            voiceLauncher.launch(intent)
        } catch (_: Exception) {
            pendingVoiceResult = null
            callback(Result.failure(IllegalStateException("No speech recognition service is installed on this device.")))
        }
    }

    /**
     * OS-backed local owner verification (Device PIN / Pattern / Fingerprint / Face via KeyguardManager).
     */
    @Suppress("DEPRECATION")
    private fun launchOsOwnerVerification(reason: String, callback: (Boolean) -> Unit) {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isDeviceSecure) {
            callback(false)
            return
        }
        val intent = km.createConfirmDeviceCredentialIntent("J.A.R.V.I.S. Owner Verification", reason)
        if (intent == null) {
            callback(false)
            return
        }
        pendingOwnerAuthCallback = callback
        runCatching { ownerCredentialLauncher.launch(intent) }.onFailure {
            pendingOwnerAuthCallback = null
            callback(false)
        }
    }

    /**
     * Opt-in on-device 1-second microphone calibration check using AudioRecord.
     * Computes local RMS signal level strictly on-device, discards raw PCM audio immediately,
     * and stores only a deletable calibration timestamp/summary in SecureVault.
     */
    @SuppressLint("MissingPermission")
    private fun runOnDeviceMicCalibration(callback: (Result<String>) -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            callback(Result.failure(SecurityException("Microphone permission is required for on-device calibration.")))
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val res = runCatching {
                val sampleRate = 16000
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, sampleRate)
                )
                val samples = ShortArray(sampleRate)
                try {
                    recorder.startRecording()
                    val read = recorder.read(samples, 0, samples.size)
                    recorder.stop()
                    if (read <= 0) throw IllegalStateException("Microphone returned no audio frames.")
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = samples[i].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read).toInt()
                    val summary = "Calibrated on-device at ${Instant.now().toString().take(19)}Z (RMS=$rms, raw audio discarded)"
                    vault.saveVoiceCalibrationSummary(summary)
                    summary
                } finally {
                    recorder.release()
                }
            }
            withContext(Dispatchers.Main) { callback(res) }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("en", "IN")
        }
    }

    override fun onDestroy() {
        tts?.shutdown()
        meshClient.disconnect()
        super.onDestroy()
    }
}
