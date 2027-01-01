package com.harunote.app

import android.annotation.SuppressLint
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (isDark) 0xFF101114.toInt() else 0xFFF6F7F9.toInt()
        window.statusBarColor = bgColor
        window.navigationBarColor = if (isDark) 0xFF1B1D22.toInt() else 0xFFFFFFFF.toInt()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }

        webView = WebView(this)
        webView.setBackgroundColor(bgColor)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(WidgetBridge(this), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })
    }

    private class WidgetBridge(private val context: Context) {
        @JavascriptInterface
        fun updateWidget(payload: String) {
            try {
                val obj = JSONObject(payload)
                val prefs = context.getSharedPreferences(HaruNoteWidget.PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit()
                    .putString(HaruNoteWidget.KEY_DATE, obj.optString("date", "오늘"))
                    .putString(HaruNoteWidget.KEY_EVENTS, obj.optString("events", "등록된 일정 없음"))
                    .putString(HaruNoteWidget.KEY_ROUTINE, obj.optString("routine", "루틴 0 / 0"))
                    .putString(HaruNoteWidget.KEY_MEMO, obj.optString("memo", "고정 메모 없음"))
                    .apply()

                val manager = AppWidgetManager.getInstance(context)
                val component = ComponentName(context, HaruNoteWidget::class.java)
                val ids = manager.getAppWidgetIds(component)
                for (id in ids) {
                    HaruNoteWidget.updateAppWidget(context, manager, id)
                }
            } catch (_: Exception) {
                // Ignore malformed payloads
            }
        }
    }
}
