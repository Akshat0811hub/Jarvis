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
 * Home-screen Favorites & Quick Communication Widget (Call, Message, Remind me).
 */
class JarvisFavoritesWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_jarvis_favorites)

            fun launchPending(code: Int, mode: String): PendingIntent {
                val intent = Intent(context, MainActivity::class.java).apply {
                    putExtra("widget_mode", mode)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                return PendingIntent.getActivity(
                    context,
                    code,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            views.setOnClickPendingIntent(R.id.widget_btn_call, launchPending(5001, "call"))
            views.setOnClickPendingIntent(R.id.widget_btn_message, launchPending(5002, "message"))
            views.setOnClickPendingIntent(R.id.widget_btn_remind, launchPending(5003, "remind"))
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
