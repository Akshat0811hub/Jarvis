package com.jarvis.ecosystem.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Visible Foreground Service showing active JARVIS Mesh connection & location status.
 * Never runs stealthily or hides tracking status from the owner.
 */
class JarvisConnectionService : Service() {
    companion object {
        const val CHANNEL_ID = "jarvis_mesh_status"
        const val ALERTS_CHANNEL_ID = "jarvis_remote_alerts"
        const val NOTIF_ID = 1001
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val statusText = intent?.getStringExtra("status") ?: "Encrypted mesh active (LAN / Private VPN)"
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. Personal AI Ecosystem")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, notification)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "J.A.R.V.I.S. Connection Status", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(ALERTS_CHANNEL_ID, "J.A.R.V.I.S. Remote Actions & Alerts", NotificationManager.IMPORTANCE_HIGH)
            )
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

/**
 * Opt-in NotificationListenerService storing recent non-sensitive notification summaries in memory
 * so the owner can ask "Jarvis, mere phone par aayi important notifications batao."
 */
class JarvisNotificationListener : NotificationListenerService() {
    companion object {
        val recentSummaries = CopyOnWriteArrayList<String>()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val extras = sbn.notification.extras
        val title = extras.getString("android.title") ?: return
        val text = extras.getCharSequence("android.text")?.toString() ?: ""
        // Never capture OTPs or password prompts
        val combined = "$title $text".lowercase()
        if (combined.contains("otp") || combined.contains("verification code") || combined.contains("password")) {
            return
        }
        val summary = "${sbn.packageName.substringAfterLast('.')}: $title — ${text.take(80)}"
        recentSummaries.add(0, summary)
        while (recentSummaries.size > 20) {
            recentSummaries.removeAt(recentSummaries.size - 1)
        }
    }
}

object PhoneRingController {
    fun ringOnce(context: Context) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val ringtone = RingtoneManager.getRingtone(context, uri)
            ringtone?.play()
        } catch (_: Exception) { }
    }
}
