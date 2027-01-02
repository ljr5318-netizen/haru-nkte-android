package com.harunote.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraImageUri: Uri? = null

    // 유튜브 플레이어 Dialog 상태 (회전·전체화면 복구용)
    private var ytDialog: Dialog? = null
    private var ytOnConfigChanged: (() -> Unit)? = null
    private var ytExitFullscreen: (() -> Unit)? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 회전해도 Dialog 창이 화면 전체를 다시 채우고, 회전 버튼 라벨이 현재 방향을 따르게 한다
        ytDialog?.let { d ->
            if (d.isShowing) {
                d.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            }
        }
        try { ytOnConfigChanged?.invoke() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { ytExitFullscreen?.invoke() } catch (_: Exception) {}
        ytExitFullscreen = null
        ytOnConfigChanged = null
        ytDialog = null
        super.onDestroy()
    }

    // WebView 기본 비디오 포스터(초록 안드로이드 로봇 아이콘) 제거용 1x1 투명 비트맵
    private fun transparentVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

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
            // 유튜브 인앱 재생(네이티브 Dialog WebView 포함)이 사용자 제스처 없이도 재생되도록
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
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
        // + WebView 기본 비디오 포스터(초록 로봇 아이콘)를 투명 1x1로 대체
        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap = transparentVideoPoster()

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

    private fun openYoutubeApp(videoId: String) {
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        try {
            // Android App Links(https://www.youtube.com/watch...) → 유튜브 앱(없으면 브라우저)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://m.youtube.com/watch?v=$videoId")))
            } catch (_: Exception) {
                // 열 수 있는 앱이 없으면 무시
            }
        }
    }

    /**
     * 유튜브 인앱 플레이어 (네이티브 Dialog + 별도 WebView)
     * - 메인 WebView는 file:///android_asset/index.html 이라 유튜브 iframe 임베드가
     *   Referer 없음으로 차단(Error 153)되지만, 이 Dialog의 WebView는
     *   https://www.youtube-nocookie.com 을 baseUrl로 loadDataWithBaseURL 하므로
     *   유효한 HTTPS Referer가 전달되어 정상 재생된다.
     * - 메인 WebView의 origin(file://)은 절대 바꾸지 않아 localStorage 기록을 보존한다.
     */
    fun showYoutubePlayerDialog(videoId: String, title: String) {
        if (isFinishing || isDestroyed) return
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        fun roundedBg(color: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(color)
        }

        // Dialog가 닫히거나 전체화면이 끝날 때 되돌릴 원래 화면 방향
        val originalOrientation = requestedOrientation
        var orientationBeforeFullscreen = originalOrientation
        var customView: View? = null
        var customCallback: WebChromeClient.CustomViewCallback? = null

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        ytDialog = dialog

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.addView(
            content,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // YouTube 플레이어의 전체화면 [ ] 전환 시 영상 뷰가 올라가는 레이어
        val fullscreenLayer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        root.addView(
            fullscreenLayer,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF16121D.toInt())
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }
        val titleView = TextView(this).apply {
            text = "▶ " + (title.ifBlank { "유튜브 영상" })
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun barButton(label: String, sizeSp: Float): Button = Button(this).apply {
            text = label
            textSize = sizeSp
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg(0xFF2F2740.toInt(), dp(20))
            backgroundTintList = ColorStateList.valueOf(0xFF2F2740.toInt())
            stateListAnimator = null
            minimumHeight = dp(44)
            minimumWidth = dp(44)
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                marginStart = dp(6)
            }
        }
        val openAppBtn = barButton("유튜브 앱", 11f).apply {
            setOnClickListener { openYoutubeApp(videoId) }
        }
        val rotateBtn = barButton("⟳ 회전", 12f)
        val closeBtn = barButton("닫기", 12f).apply {
            setOnClickListener { dialog.dismiss() }
        }
        bar.addView(titleView)
        bar.addView(openAppBtn)
        bar.addView(rotateBtn)
        bar.addView(closeBtn)
        content.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 현재 화면 방향에 맞춰 "다음에 눌러 바뀔 방향"을 라벨로 보여 준다
        fun updateRotateLabel() {
            val landscapeNow = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            rotateBtn.text = if (landscapeNow) "⟳ 세로로" else "⟳ 가로로"
        }
        updateRotateLabel()
        rotateBtn.setOnClickListener {
            val landscapeNow = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (landscapeNow) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        fun setDialogSystemBarsHidden(hidden: Boolean) {
            try {
                val w = dialog.window ?: return
                val controller = WindowCompat.getInsetsController(w, w.decorView)
                if (hidden) {
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    controller.show(WindowInsetsCompat.Type.systemBars())
                }
            } catch (_: Exception) {
            }
        }

        fun exitFullscreen(notifyPlayer: Boolean) {
            val cv = customView ?: return
            customView = null
            try {
                fullscreenLayer.removeView(cv)
            } catch (_: Exception) {
            }
            fullscreenLayer.visibility = View.GONE
            setDialogSystemBarsHidden(false)
            // 전체화면 직전 방향(회전 버튼으로 고른 방향 포함)으로 복구
            requestedOrientation = orientationBeforeFullscreen
            val cb = customCallback
            customCallback = null
            if (notifyPlayer) {
                try {
                    cb?.onCustomViewHidden()
                } catch (_: Exception) {
                }
            }
        }

        val playerWeb = WebView(this)
        playerWeb.setBackgroundColor(Color.BLACK)
        playerWeb.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        playerWeb.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap = transparentVideoPoster()

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    try {
                        callback?.onCustomViewHidden()
                    } catch (_: Exception) {
                    }
                    return
                }
                orientationBeforeFullscreen = requestedOrientation
                customView = view
                customCallback = callback
                (view.parent as? ViewGroup)?.removeView(view)
                fullscreenLayer.removeAllViews()
                fullscreenLayer.addView(
                    view,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                fullscreenLayer.visibility = View.VISIBLE
                // 유튜브 전체화면: 가로 고정 + 상태바/내비게이션바 숨김
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                setDialogSystemBarsHidden(true)
            }

            override fun onHideCustomView() {
                exitFullscreen(true)
            }
        }
        playerWeb.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (!request.isForMainFrame) return false
                if (url.startsWith("https://www.youtube-nocookie.com/") || url.startsWith("https://www.youtube.com/embed/")) return false
                if (!url.startsWith("http://") && !url.startsWith("https://")) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
        val embedUrl = "https://www.youtube-nocookie.com/embed/$videoId?autoplay=1&rel=0&playsinline=1"
        val embedHtml = """
            <!DOCTYPE html><html lang="ko"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0">
            <style>html,body{margin:0;padding:0;height:100%;background:#000;overflow:hidden}iframe{position:fixed;inset:0;width:100%;height:100%;border:0;display:block}</style>
            </head><body><iframe src="$embedUrl" referrerpolicy="strict-origin-when-cross-origin" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share; fullscreen" allowfullscreen></iframe></body></html>
        """.trimIndent()
        playerWeb.loadDataWithBaseURL("https://www.youtube-nocookie.com", embedHtml, "text/html", "utf-8", null)
        playerWeb.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)

        content.addView(playerWeb)
        dialog.setContentView(root)

        ytOnConfigChanged = { updateRotateLabel() }
        ytExitFullscreen = {
            exitFullscreen(false)
            requestedOrientation = originalOrientation
        }

        // 전체화면 중 뒤로가기: Dialog를 닫지 않고 전체화면만 해제
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && customView != null) {
                if (event.action == KeyEvent.ACTION_UP) exitFullscreen(true)
                true
            } else {
                false
            }
        }

        dialog.setOnDismissListener {
            // 전체화면·가로 회전 중에 닫혀도 방향과 시스템 바를 반드시 원상 복구
            try {
                exitFullscreen(false)
            } catch (_: Exception) {
            }
            requestedOrientation = originalOrientation
            try {
                WindowCompat.getInsetsController(window, window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
            } catch (_: Exception) {
            }
            if (ytOnConfigChanged != null) ytOnConfigChanged = null
            ytExitFullscreen = null
            if (ytDialog === dialog) ytDialog = null
            try {
                playerWeb.stopLoading()
                playerWeb.loadUrl("about:blank")
                playerWeb.destroy()
            } catch (_: Exception) {
            }
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setBackgroundDrawableResource(android.R.color.black)
        }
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

        /**
         * 유튜브 영상 재생: file:// 페이지의 깨진 iframe 대신 네이티브 HTTPS Referer Dialog로 재생
         */
        @JavascriptInterface
        fun openYoutubePlayer(videoId: String, title: String) {
            val vid = videoId.trim()
            if (vid.isEmpty() || vid.length > 32) return
            for (c in vid) {
                if (!(c.isLetterOrDigit() || c == '-' || c == '_')) return
            }
            val act = context as? MainActivity ?: return
            val safeTitle = title.take(120)
            act.runOnUiThread { act.showYoutubePlayerDialog(vid, safeTitle) }
        }
    }
}
