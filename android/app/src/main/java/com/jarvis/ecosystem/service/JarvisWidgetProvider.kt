package com.jarvis.ecosystem.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.jarvis.ecosystem.MainActivity
import com.jarvis.ecosystem.R

/**
 * 1-tap Home Screen Command Bar Widget for OnePlus.
 * Shows live tunnel status and launches J.A.R.V.I.S. directly into voice/command bar mode.
 */
class JarvisWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        JarvisRuntime.ensureInitialized(context)
        val status = JarvisRuntime.meshClient.displayStatusLabel()
        val laptopName = JarvisRuntime.vault.loadPairedLaptop()?.deviceName ?: "Pair Laptop"

        for (widgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.jarvis_widget)
            views.setTextViewText(R.id.widget_status_text, "$status • $laptopName")

            val voiceIntent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VOICE_COMMAND
                putExtra(JarvisVoiceInteractionSession.EXTRA_FROM_WATCH_ASSIST, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val voicePi = PendingIntent.getActivity(
                context, 5001, voiceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_voice_btn, voicePi)

            val openIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val openPi = PendingIntent.getActivity(
                context, 5002, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPi)

            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }
}
