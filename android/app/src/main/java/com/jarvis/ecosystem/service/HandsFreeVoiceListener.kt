package com.jarvis.ecosystem.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat

/**
 * Explicit opt-in hands-free continuous voice listener using Android's official SpeechRecognizer.
 * Listens for the configured wake phrase (default: "hey oneplus", also accepts "hey jarvis"),
 * supports both one-shot ("Hey OnePlus, open YouTube") and two-step ("Hey OnePlus" -> command),
 * and allows direct follow-up answers when JARVIS asks "Laptop or Phone?".
 * Always displays a visible listening state in the UI and stops immediately when toggled OFF.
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
    private var isRunning = false
    private var isPausedForTts = false
    private var awaitingCommandAfterWake = false

    private val recognizerIntent: Intent
        get() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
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
        mainHandler.post { initAndListen() }
    }

    fun stop() {
        isRunning = false
        awaitingCommandAfterWake = false
        mainHandler.removeCallbacksAndMessages(null)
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

    fun pauseTemporarilyForTts(durationMs: Long = 2200L) {
        if (!isRunning) return
        isPausedForTts = true
        mainHandler.post {
            runCatching { recognizer?.cancel() }
        }
        mainHandler.postDelayed({
            isPausedForTts = false
            if (isRunning) scheduleRestart(250L)
        }, durationMs)
    }

    private fun initAndListen() {
        if (!isRunning || isPausedForTts) return
        runCatching {
            recognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    val wake = getWakePhrase().uppercase()
                    onStatusChanged(
                        when {
                            isAwaitingFollowUp() -> "LISTENING: Say 'Laptop' or 'Phone'..."
                            awaitingCommandAfterWake -> "LISTENING FOR YOUR COMMAND..."
                            else -> "HANDS-FREE ACTIVE • Say '$wake'"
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
                    if (!isRunning || isPausedForTts) return
                    val delay = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 900L else 450L
                    scheduleRestart(delay)
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val spoken = matches.firstOrNull()?.trim().orEmpty()
                    if (spoken.isNotBlank()) {
                        handleSpokenText(spoken)
                    }
                    if (isRunning && !isPausedForTts) {
                        scheduleRestart(350L)
                    }
                }
            })
            recognizer = sr
            sr.startListening(recognizerIntent)
        }.onFailure { err ->
            onStatusChanged("Hands-Free error: ${err.message}")
            scheduleRestart(1500L)
        }
    }

    private fun handleSpokenText(spoken: String) {
        val lower = spoken.lowercase().trim()

        // Direct follow-up when JARVIS asked "Laptop or Phone?"
        if (isAwaitingFollowUp()) {
            awaitingCommandAfterWake = false
            onCommandRecognized(spoken)
            return
        }

        // Two-step mode: user already said "Hey OnePlus" and is now saying the command
        if (awaitingCommandAfterWake) {
            awaitingCommandAfterWake = false
            onCommandRecognized(spoken)
            return
        }

        val wakeVariants = listOf(
            getWakePhrase().lowercase().trim(),
            "hey oneplus",
            "hey one plus",
            "ok oneplus",
            "hey jarvis"
        ).distinct().filter { it.isNotBlank() }

        val matchedWake = wakeVariants.firstOrNull { lower.contains(it) }
        if (matchedWake != null) {
            val idx = lower.indexOf(matchedWake) + matchedWake.length
            val remainder = spoken.substring(minOf(idx, spoken.length)).trim(' ', ',', ':', '.')
            if (remainder.isNotBlank()) {
                // One-shot: "Hey OnePlus, open YouTube"
                onCommandRecognized(remainder)
            } else {
                // Two-step: "Hey OnePlus" -> prompt and capture next phrase
                awaitingCommandAfterWake = true
                onWakeDetectedAwaitCommand()
            }
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (isRunning && !isPausedForTts) {
                initAndListen()
            }
        }, delayMs)
    }
}
