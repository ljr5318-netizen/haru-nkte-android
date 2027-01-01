package com.harunote.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class HaruNoteWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateAppWidget(context, appWidgetManager, appWidgetId)
        }
    }

    companion object {
        const val PREFS_NAME = "harunote_widget_prefs"
        const val KEY_DATE = "date"
        const val KEY_EVENTS = "events"
        const val KEY_ROUTINE = "routine"
        const val KEY_MEMO = "memo"

        fun updateAppWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val date = prefs.getString(KEY_DATE, "오늘") ?: "오늘"
            val events = prefs.getString(KEY_EVENTS, "앱을 열어 일정을 확인하세요") ?: "등록된 일정 없음"
            val routine = prefs.getString(KEY_ROUTINE, "루틴 체크하기") ?: "루틴 0 / 0"
            val memo = prefs.getString(KEY_MEMO, "고정 메모가 여기에 표시돼요") ?: "고정 메모 없음"

            val views = RemoteViews(context.packageName, R.layout.widget_harunote)
            views.setTextViewText(R.id.widget_date, date)
            views.setTextViewText(R.id.widget_routine, routine)
            views.setTextViewText(R.id.widget_events, events)
            views.setTextViewText(R.id.widget_memo, memo)

            val intent = Intent(context, MainActivity::class.java)
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pendingIntent)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
