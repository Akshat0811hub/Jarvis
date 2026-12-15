package com.jarvis.ecosystem.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Silent, zero-lag, explicit opt-in Hands-Free Voice Listener.
 *
 * Stage 1 (Silent VAD): Uses a lightweight local AudioRecord energy monitor so there are
 * ZERO annoying "tun-tun" SpeechRecognizer restart beeps and ZERO UI lag while idle.
 * Stage 2 (Speech Capture): Only invokes Android SpeechRecognizer when actual voice audio
 * is detected (or immediately when awaiting a command/follow-up), briefly muting system
 * notification chimes around startListening() so it stays quiet and responsive.
 */
class HandsFreeVoiceListener(
    private val context: Context,
    private val getWakePhrase: () -> String,
    private val isAwaitingFollowUp: () -> Boolean,
    private val onStatusChanged: (String) -> Unit,
    private val onWakeDetectedAwaitCommand: () -> Unit,
    private val onCommandRecognized: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var isPausedForTts = false

    @Volatile
    private var isRecognizerBusy = false

    @Volatile
    private var awaitingCommandAfterWake = false

    @Volatile
    private var vadThread: Thread? = null

    private val recognizerIntent: Intent
        get() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
        }

    fun start() {
        if (isRunning) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onStatusChanged("Microphone permission required for Hands-Free mode.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onStatusChanged("Android SpeechRecognizer is unavailable on this device.")
            return
        }
        isRunning = true
        enableBluetoothHeadsetMicIfConnected()
        onStatusChanged("HANDS-FREE READY (Silent) • Say '${getWakePhrase().uppercase()}'")
        startSilentVadLoop()
    }

    /**
     * Routes audio capture through connected Bluetooth earbuds/headset (SCO / BLE Headset)
     * so "Hello OnePlus" / "Hey OnePlus" activates seamlessly even when wearing earbuds.
     */
    @Suppress("DEPRECATION")
    private fun enableBluetoothHeadsetMicIfConnected() {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDevice != null) {
                    am.setCommunicationDevice(btDevice)
                }
            } else if (am.isBluetoothScoAvailableOffCall) {
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseBluetoothHeadsetMic() {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else if (am.isBluetoothScoOn) {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
        }
    }

    fun stop() {
        isRunning = false
        awaitingCommandAfterWake = false
        isRecognizerBusy = false
        releaseBluetoothHeadsetMic()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { vadThread?.interrupt() }
        vadThread = null
        mainHandler.post {
            runCatching {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
            onStatusChanged("Hands-Free Mic OFF")
        }
    }

    fun pauseTemporarilyForTts(durationMs: Long = 2400L) {
        if (!isRunning) return
        isPausedForTts = true
        mainHandler.post {
            runCatching { recognizer?.cancel() }
            isRecognizerBusy = false
        }
        mainHandler.postDelayed({
            isPausedForTts = false
            if (isRunning && (awaitingCommandAfterWake || isAwaitingFollowUp())) {
                triggerSpeechCapture()
            }
        }, durationMs)
    }

    /**
     * Stage 1: Silent local Voice Activity Detection (VAD).
     * Never plays any beep while waiting for you to speak!
     */
    @SuppressLint("MissingPermission")
    private fun startSilentVadLoop() {
        vadThread = thread(start = true, isDaemon = true, name = "JarvisSilentVad") {
            val sampleRate = 16000
            val frameSize = 1600 // 100ms
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(frameSize * 2)

            while (isRunning) {
                if (isPausedForTts || isRecognizerBusy) {
                    try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    continue
                }

                // If we already detected wake word or asked "Laptop or Phone?", go straight to STT
                if (awaitingCommandAfterWake || isAwaitingFollowUp()) {
                    mainHandler.post { triggerSpeechCapture() }
                    try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                    continue
                }

                var recorder: AudioRecord? = null
                try {
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf
                    )
                    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                        recorder.release()
                        Thread.sleep(500)
                        continue
                    }

                    val buffer = ShortArray(frameSize)
                    recorder.startRecording()
                    var loudFrames = 0

                    while (isRunning && !isPausedForTts && !isRecognizerBusy && !awaitingCommandAfterWake && !isAwaitingFollowUp()) {
                        val read = recorder.read(buffer, 0, buffer.size)
                        if (read <= 0) break
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val s = buffer[i].toDouble()
                            sumSq += s * s
                        }
                        val rms = sqrt(sumSq / read)
                        // Sensitive low-volume speech threshold (~260 RMS catches soft indoor voice without idle spam)
                        if (rms > 260.0) {
                            loudFrames++
                            if (loudFrames >= 2) {
                                // Voice detected! Release AudioRecord immediately so SpeechRecognizer gets the mic
                                break
                            }
                        } else {
                            loudFrames = 0
                        }
                    }

                    runCatching { recorder.stop() }
                    runCatching { recorder.release() }
                    recorder = null

                    if (isRunning && !isPausedForTts && !isRecognizerBusy && loudFrames >= 2) {
                        mainHandler.post { triggerSpeechCapture() }
                        // Wait briefly so main thread sets isRecognizerBusy
                        Thread.sleep(300)
                    }
                } catch (_: InterruptedException) {
                    runCatching { recorder?.release() }
                    break
                } catch (_: Exception) {
                    runCatching { recorder?.release() }
                    try { Thread.sleep(500) } catch (_: InterruptedException) { break }
                }
            }
        }
    }

    /**
     * Stage 2: Runs Android SpeechRecognizer once without touching system notification volume.
     * Relies on Stage 1 silent VAD to avoid idle restart chimes and releases the mic promptly.
     */
    private fun triggerSpeechCapture() {
        if (!isRunning || isPausedForTts || isRecognizerBusy) return
        isRecognizerBusy = true

        runCatching {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                recognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        onStatusChanged(
                            when {
                                isAwaitingFollowUp() -> "LISTENING: Say 'Laptop' or 'Phone'..."
                                awaitingCommandAfterWake -> "LISTENING FOR YOUR COMMAND..."
                                else -> "HEARING SPEECH..."
                            }
                        )
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onPartialResults(partialResults: Bundle?) {}

                    override fun onError(error: Int) {
                        isRecognizerBusy = false
                        if (!isRunning) return
                        onStatusChanged("HANDS-FREE READY (Silent) • Say '${getWakePhrase().uppercase()}'")
                    }

                    override fun onResults(results: Bundle?) {
                        isRecognizerBusy = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        if (matches.isNotEmpty()) {
                            handleSpokenAlternatives(matches)
                        }
                        if (isRunning && !awaitingCommandAfterWake && !isAwaitingFollowUp()) {
                            onStatusChanged("HANDS-FREE READY (Silent) • Say '${getWakePhrase().uppercase()}'")
                        }
                    }
                })
            }
            recognizer?.startListening(recognizerIntent)
        }.onFailure { err ->
            isRecognizerBusy = false
            onStatusChanged("Hands-Free error: ${err.message}")
        }
    }

    private fun handleSpokenAlternatives(matches: List<String>) {
        val primary = matches.firstOrNull()?.trim().orEmpty()
        if (primary.isBlank()) return

        // Direct follow-up when JARVIS asked "Laptop or Phone?"
        if (isAwaitingFollowUp()) {
            awaitingCommandAfterWake = false
            onCommandRecognized(primary)
            return
        }

        // Two-step mode: user already said "Hey OnePlus" and is now saying the command
        if (awaitingCommandAfterWake) {
            awaitingCommandAfterWake = false
            onCommandRecognized(primary)
            return
        }

        val wakeVariants = listOf(
            getWakePhrase().lowercase().trim(),
            "hello oneplus",
            "hello one plus",
            "hello 1+",
            "hey oneplus",
            "hey one plus",
            "ok oneplus",
            "ok one plus",
            "a one plus",
            "hey 1+",
            "oneplus",
            "one plus",
            "1+",
            "hey jarvis",
            "hello jarvis",
            "jarvis"
        ).distinct().filter { it.isNotBlank() }

        // Check ALL top recognition alternatives so STT variations ("one plus", "1+", "oneplus") always match!
        for (candidate in matches) {
            val lower = candidate.lowercase().trim()
            val matchedWake = wakeVariants.firstOrNull { lower.contains(it) }
            if (matchedWake != null) {
                val idx = lower.indexOf(matchedWake) + matchedWake.length
                val remainder = candidate.substring(minOf(idx, candidate.length)).trim(' ', ',', ':', '.')
                if (remainder.isNotBlank()) {
                    onCommandRecognized(remainder)
                } else {
                    awaitingCommandAfterWake = true
                    onWakeDetectedAwaitCommand()
                    // Brief pause so "Yes sir" finishes speaking, then immediately open mic for next-line command
                    pauseTemporarilyForTts(950L)
                }
                return
            }
        }
    }
}
