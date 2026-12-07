package com.jarvis.ecosystem

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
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
import com.jarvis.ecosystem.service.PhoneRingController
import com.jarvis.ecosystem.ui.JarvisApp
import com.jarvis.ecosystem.ui.theme.JarvisTheme
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {

    private lateinit var vault: SecureVault
    private lateinit var meshClient: JarvisMeshClient
    private lateinit var locationEngine: PhoneLocationEngine
    private var tts: TextToSpeech? = null
    private var pendingVoiceCallback: ((String) -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        val spoken = matches?.firstOrNull()
        if (!spoken.isNullOrBlank()) {
            pendingVoiceCallback?.invoke(spoken)
        }
        pendingVoiceCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        vault = SecureVault(applicationContext)
        meshClient = JarvisMeshClient(vault)
        locationEngine = PhoneLocationEngine(applicationContext, vault.localIdentity.deviceId, vault.localIdentity.deviceName)
        tts = TextToSpeech(this, this)

        meshClient.onIncomingLaptopCommand = { cmd ->
            when (cmd.action) {
                "device.ring" -> PhoneRingController.ringOnce(applicationContext)
                "device.lock" -> JarvisDeviceAdminReceiver.lockPhoneIfAuthorized(applicationContext)
                "location.get" -> lifecycleScope.launch {
                    val loc = locationEngine.captureCurrentLocation()
                    meshClient.pushLocationUpdate(loc)
                }
                "app.open" -> {
                    val alias = cmd.parameters["app"]?.lowercase()?.trim() ?: ""
                    val pkg = when (alias) {
                        "whatsapp" -> "com.whatsapp"
                        "youtube" -> "com.google.android.youtube"
                        "instagram" -> "com.instagram.android"
                        "chrome" -> "com.android.chrome"
                        "maps" -> "com.google.android.apps.maps"
                        "gmail" -> "com.google.android.gm"
                        "telegram" -> "org.telegram.messenger"
                        "spotify" -> "com.spotify.music"
                        "settings" -> "com.android.settings"
                        else -> null
                    }
                    if (pkg != null) {
                        runOnUiThread {
                            val launch = packageManager.getLaunchIntentForPackage(pkg)
                            if (launch != null) {
                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { startActivity(launch) }
                                // Also post an instant tap notification in case Android background-launch limits apply
                                val pi = android.app.PendingIntent.getActivity(
                                    this,
                                    pkg.hashCode(),
                                    launch,
                                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                                )
                                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                                val notif = NotificationCompat.Builder(this, JarvisConnectionService.CHANNEL_ID)
                                    .setContentTitle("J.A.R.V.I.S. Remote Launch")
                                    .setContentText("Tap to open $alias")
                                    .setSmallIcon(android.R.drawable.ic_media_play)
                                    .setContentIntent(pi)
                                    .setAutoCancel(true)
                                    .build()
                                nm.notify(pkg.hashCode(), notif)
                            }
                        }
                    }
                }
                "notify.send" -> {
                    val title = cmd.parameters["title"] ?: "J.A.R.V.I.S. Laptop"
                    val msg = cmd.parameters["message"] ?: ""
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    val notif = NotificationCompat.Builder(this, JarvisConnectionService.CHANNEL_ID)
                        .setContentTitle(title)
                        .setContentText(msg)
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setAutoCancel(true)
                        .build()
                    nm.notify((System.currentTimeMillis() % 10000).toInt(), notif)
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
                    onSpeak = { text -> tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-tts") },
                    onStartVoiceInput = { cb -> launchSpeechRecognition(cb) }
                )
            }
        }
    }

    private fun requestCorePermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun startVisibleForegroundService() {
        runCatching {
            val svc = Intent(this, JarvisConnectionService::class.java)
            ContextCompat.startForegroundService(this, svc)
        }
    }

    private fun launchSpeechRecognition(callback: (String) -> Unit) {
        pendingVoiceCallback = callback
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to JARVIS (English / Hindi / Hinglish)")
        }
        runCatching { voiceLauncher.launch(intent) }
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
