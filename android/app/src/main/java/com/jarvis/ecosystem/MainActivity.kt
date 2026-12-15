package com.jarvis.ecosystem

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.net.Uri
import com.jarvis.ecosystem.service.JarvisConnectionService
import com.jarvis.ecosystem.service.JarvisRuntime
import com.jarvis.ecosystem.service.JarvisVoiceInteractionSession
import com.jarvis.ecosystem.ui.JarvisApp
import com.jarvis.ecosystem.ui.theme.JarvisTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.Locale
import kotlin.math.sqrt

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var voiceLaunchCounter by mutableIntStateOf(0)
    private var sharedTextPayload by mutableStateOf<String?>(null)
    private var sharedImageUri by mutableStateOf<Uri?>(null)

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

        // Service-owned runtime: MainActivity observes it and NEVER tears down the WebSocket onDestroy
        JarvisRuntime.ensureInitialized(applicationContext)
        JarvisConnectionService.start(applicationContext)

        tts = TextToSpeech(this, this)
        if (isVoiceAssistIntent(intent)) {
            voiceLaunchCounter++
        }
        captureShareIntent(intent)

        requestCorePermissions()

        setContent {
            JarvisTheme {
                JarvisApp(
                    vault = JarvisRuntime.vault,
                    meshClient = JarvisRuntime.meshClient,
                    locationEngine = JarvisRuntime.locationEngine,
                    voiceLaunchTrigger = voiceLaunchCounter,
                    sharedTextFromIntent = sharedTextPayload,
                    sharedImageUriFromIntent = sharedImageUri,
                    onConsumeSharedPayload = {
                        sharedTextPayload = null
                        sharedImageUri = null
                    },
                    onSpeak = { text ->
                        if (JarvisRuntime.vault.isSpeakResponsesEnabled()) {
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isVoiceAssistIntent(intent)) {
            voiceLaunchCounter++
        }
        captureShareIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun captureShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val type = intent.type ?: return
        if (type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let {
                sharedTextPayload = it
            }
        } else if (type.startsWith("image/")) {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (uri != null) sharedImageUri = uri
        }
    }

    private fun isVoiceAssistIntent(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        return action == Intent.ACTION_VOICE_COMMAND ||
            action == Intent.ACTION_ASSIST ||
            action == "android.speech.action.VOICE_SEARCH_HANDS_FREE" ||
            intent.getBooleanExtra(JarvisVoiceInteractionSession.EXTRA_FROM_WATCH_ASSIST, false)
    }

    private fun requestCorePermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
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
                    JarvisRuntime.vault.saveVoiceCalibrationSummary(summary)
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
            tts?.setSpeechRate(1.05f)
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        }
    }

    override fun onDestroy() {
        tts?.shutdown()
        // IMPORTANT: Do NOT call meshClient.disconnect() here!
        // JarvisConnectionService owns the live WebSocket tunnel across screen lock and Activity recreation.
        super.onDestroy()
    }
}
