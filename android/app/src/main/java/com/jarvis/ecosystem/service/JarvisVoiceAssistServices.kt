package com.jarvis.ecosystem.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.jarvis.ecosystem.MainActivity

/**
 * Official Android VoiceInteractionService so J.A.R.V.I.S. appears in OnePlus:
 * Settings -> Apps -> Default apps -> Digital assistant app.
 * When selected, pressing the NoiseFit Endeavour Pro lower button (Bluetooth HFP voice trigger)
 * launches J.A.R.V.I.S. directly into voice listening mode.
 */
class JarvisVoiceInteractionService : VoiceInteractionService()

class JarvisVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return JarvisVoiceInteractionSession(this)
    }
}

class JarvisVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val launch = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VOICE_COMMAND
            putExtra(EXTRA_FROM_WATCH_ASSIST, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        runCatching { context.startActivity(launch) }
        hide()
    }

    companion object {
        const val EXTRA_FROM_WATCH_ASSIST = "com.jarvis.ecosystem.EXTRA_FROM_WATCH_ASSIST"
    }
}

/**
 * Android Quick Settings Tile ("J.A.R.V.I.S.") for 1-tap voice command & laptop status from the shade.
 */
class JarvisQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        JarvisRuntime.ensureInitialized(applicationContext)
        qsTile?.apply {
            val status = JarvisRuntime.meshClient.displayStatusLabel()
            label = "J.A.R.V.I.S."
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = status
            }
            state = if (status.startsWith("Connected")) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VOICE_COMMAND
            putExtra(JarvisVoiceInteractionSession.EXTRA_FROM_WATCH_ASSIST, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                4001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
