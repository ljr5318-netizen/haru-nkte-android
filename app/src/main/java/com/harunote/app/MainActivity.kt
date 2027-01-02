package com.harunote.app

import android.annotation.SuppressLint
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraImageUri: Uri? = null

    // <input type="file" accept="image/*"> 결과 처리 (갤러리 선택 · 카메라 촬영 모두)
    private val fileChooserLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            if (callback == null) return@registerForActivityResult
            val data = result.data
            val uris: Array<Uri>? = when {
                result.resultCode != Activity.RESULT_OK -> null
                data == null || (data.data == null && data.clipData == null) -> cameraImageUri?.let { arrayOf(it) }
                else -> {
                    val parsed = WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
                    if (parsed != null && parsed.isNotEmpty()) parsed else cameraImageUri?.let { arrayOf(it) }
                }
            }
            callback.onReceiveValue(uris)
        }

    private fun createCameraIntent(): Intent? {
        return try {
            val dir = File(cacheDir, "capture").apply { mkdirs() }
            val file = File(dir, "photo_${System.currentTimeMillis()}.jpg")
            cameraImageUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, cameraImageUri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
            cameraImageUri = null
            null
        }
    }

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
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.webViewClient = object : WebViewClient() {
            // 유튜브 탭의 "채널 열기 >" · "유튜브에서 보기 ↗" 같은 외부 http(s) 링크는
            // WebView 안이 아니라 유튜브 앱/외부 브라우저(ACTION_VIEW)로 연다.
            // (인앱 재생 iframe 내부 이동은 isForMainFrame=false 라 여기서 가로채지 않는다)
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (!request.isForMainFrame) return false
                if (!url.startsWith("http://") && !url.startsWith("https://")) return false
                return try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
        // 식단 사진 · 기념일 스토리 사진의 <input type="file" accept="image/*"> 가
        // APK WebView 에서도 열리도록 갤러리 선택 + 카메라 촬영 선택창을 띄운다
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    cameraImageUri = null
                    val accept = params?.acceptTypes?.firstOrNull { it.isNotBlank() } ?: "image/*"
                    val mime = if (accept.startsWith("image") || accept.contains("image")) "image/*" else "*/*"
                    val allowMultiple = params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    val galleryIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mime
                        if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    val cameraIntent = createCameraIntent()
                    val chooser = Intent(Intent.ACTION_CHOOSER).apply {
                        putExtra(Intent.EXTRA_INTENT, galleryIntent)
                        putExtra(Intent.EXTRA_TITLE, "사진 선택 또는 촬영")
                        if (cameraIntent != null) putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cameraIntent))
                    }
                    fileChooserLauncher.launch(chooser)
                    true
                } catch (_: Exception) {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                    false
                }
            }
        }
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
