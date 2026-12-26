package com.infohub.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.infohub.app.InfoHubApp
import com.infohub.app.R
import com.infohub.app.data.RadarItem
import com.infohub.app.service.RadarPatrolScheduler
import com.infohub.app.ui.MainActivity
import com.infohub.app.ui.QuickClipBridgeActivity

class InfoHubWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (appWidgetIds.isEmpty()) return
        val app = context.applicationContext as? InfoHubApp ?: return
        val pendingResult = goAsync()
        app.executor.execute {
            try {
                val topItems = app.dbHelper.queryTopRadarItems(3)
                for (widgetId in appWidgetIds) {
                    val views = buildRemoteViews(context, topItems)
                    appWidgetManager.updateAppWidget(widgetId, views)
                }
            } catch (_: Throwable) {
                // Keep previous widget snapshot on transient failure
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_MANUAL_REFRESH) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, InfoHubWidgetProvider::class.java)
            )
            if (ids.isNotEmpty()) {
                val statusViews = RemoteViews(context.packageName, R.layout.widget_infohub)
                statusViews.setTextViewText(
                    R.id.btnWidgetRefresh,
                    context.getString(R.string.widget_btn_refreshing)
                )
                manager.partiallyUpdateAppWidget(ids, statusViews)
            }
            RadarPatrolScheduler.scheduleImmediateWidgetRefresh(context)
            return
        }
        super.onReceive(context, intent)
    }

    private fun buildRemoteViews(context: Context, topItems: List<RadarItem>): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_infohub)
        views.setTextViewText(R.id.btnWidgetRefresh, context.getString(R.string.widget_btn_refresh))

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPi = PendingIntent.getActivity(
            context,
            REQ_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.tvWidgetTitle, openAppPi)

        val quickClipIntent = Intent(context, QuickClipBridgeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        }
        val quickClipPi = PendingIntent.getActivity(
            context,
            REQ_QUICK_CLIP,
            quickClipIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.btnWidgetQuickClip, quickClipPi)

        val refreshIntent = Intent(context, InfoHubWidgetProvider::class.java).apply {
            action = ACTION_MANUAL_REFRESH
        }
        val refreshPi = PendingIntent.getBroadcast(
            context,
            REQ_MANUAL_REFRESH,
            refreshIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.btnWidgetRefresh, refreshPi)

        val rowIds = intArrayOf(R.id.widgetRow1, R.id.widgetRow2, R.id.widgetRow3)
        val scoreIds = intArrayOf(R.id.tvWidgetScore1, R.id.tvWidgetScore2, R.id.tvWidgetScore3)
        val titleIds = intArrayOf(R.id.tvWidgetItem1, R.id.tvWidgetItem2, R.id.tvWidgetItem3)

        if (topItems.isEmpty()) {
            views.setViewVisibility(R.id.tvWidgetEmpty, View.VISIBLE)
            for (i in 0 until 3) {
                views.setViewVisibility(rowIds[i], View.GONE)
            }
        } else {
            views.setViewVisibility(R.id.tvWidgetEmpty, View.GONE)
            for (i in 0 until 3) {
                val item = topItems.getOrNull(i)
                if (item != null) {
                    views.setViewVisibility(rowIds[i], View.VISIBLE)
                    views.setTextViewText(
                        scoreIds[i],
                        context.getString(R.string.widget_score_badge, item.score)
                    )
                    views.setTextViewText(titleIds[i], item.title)
                    val itemIntent = Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                    val itemPi = PendingIntent.getActivity(
                        context,
                        REQ_ITEM_BASE + i,
                        itemIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(rowIds[i], itemPi)
                } else {
                    views.setViewVisibility(rowIds[i], View.GONE)
                }
            }
        }
        return views
    }

    companion object {
        const val ACTION_MANUAL_REFRESH = "com.infohub.app.widget.ACTION_MANUAL_REFRESH"
        private const val REQ_OPEN_APP = 4100
        private const val REQ_QUICK_CLIP = 4101
        private const val REQ_MANUAL_REFRESH = 4102
        private const val REQ_ITEM_BASE = 4110

        fun requestUpdate(context: Context) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = manager.getAppWidgetIds(
                ComponentName(appCtx, InfoHubWidgetProvider::class.java)
            )
            if (ids.isEmpty()) return
            val updateIntent = Intent(appCtx, InfoHubWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            appCtx.sendBroadcast(updateIntent)
        }
    }
}
