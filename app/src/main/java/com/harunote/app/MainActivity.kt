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
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class MainActivity : AppCompatActivity() {

    companion object {
        // 앱에 내장된(assets) 화면 번들의 기본 버전. ota/manifest.json 의 version 과 비교한다.
        private const val OTA_BUILTIN_VERSION = "2027.01.02.4"
        private const val OTA_MANIFEST_URL = "https://raw.githubusercontent.com/ljr5318-netizen/haru-nkte-android/main/ota/manifest.json"
        private const val OTA_URL_PREFIX = "https://raw.githubusercontent.com/ljr5318-netizen/haru-nkte-android/"
        private const val OTA_PREFS = "harunote_ota"
        private const val OTA_KEY_VERSION = "ota_version"
        private const val OTA_KEY_MIGRATED = "legacy_migrated"
        private const val OTA_KEY_PENDING = "legacy_pending"
        private const val OTA_TIMEOUT_MS = 10_000
        private const val OTA_MAX_FILE_BYTES = 8L * 1024L * 1024L
        // 메인 WebView 는 이 가상 https origin 으로 로드한다.
        // (file:///android_asset/ URL 은 shouldInterceptRequest 가 호출되지 않아 OTA 파일로 바꿔치기할 수 없다)
        private const val APP_HOST = "appassets.androidplatform.net"
        private const val APP_BASE_URL = "https://appassets.androidplatform.net/"
        private const val APP_INDEX_URL = "https://appassets.androidplatform.net/index.html"
        private const val ASSET_BASE_URL = "file:///android_asset/"
        private val OTA_PATH_PATTERN = Regex("^(index\\.html|apps/home-life\\.html|games/[a-z0-9_-]+\\.html)$")
        private val ASSET_REL_PATTERN = Regex("^[A-Za-z0-9_./-]+$")
        private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")
        private const val BACK_EXIT_WINDOW_MS = 2000L
        // 유튜브 자동 이어보기: 영상별 마지막 재생 위치 (videoId -> JSON {sec, dur, updatedAt})
        private const val YT_RESUME_PREFS = "yt_resume_prefs"
    }

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraImageUri: Uri? = null

    // 인앱 OTA 상태
    private val otaLock = Any()
    @Volatile
    private var otaRunning = false
    @Volatile
    private var legacyDelivered = false
    @Volatile
    private var legacyDumpPhase = false
    private var lastBackPressTime = 0L

    // 유튜브 플레이어 Dialog 상태 (회전·전체화면 복구용)
    private var ytDialog: Dialog? = null
    private var ytOnConfigChanged: (() -> Unit)? = null
    private var ytExitFullscreen: (() -> Unit)? = null

    // 유튜브 이어보기: 플레이어가 마지막으로 보고한 위치 (3초마다 · 일시정지 · 닫기·pause 시 저장)
    @Volatile
    private var ytResumeVideoId: String? = null
    @Volatile
    private var ytResumeLastSec: Int = -1
    @Volatile
    private var ytResumeLastDur: Int = 0

    override fun onPause() {
        persistYoutubePosition()
        super.onPause()
    }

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
                // 앱 내부(가상 https origin) 이동은 WebView 안에서 처리한다
                if (url.startsWith(APP_BASE_URL)) return false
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

            // 인앱 OTA: 가상 https origin 요청을 여기서 파일로 돌려준다.
            // 1) filesDir/ota/<경로> 파일이 있으면 그 파일, 2) 없으면 APK 내장 assets/<경로>.
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                return interceptAppRequest(request?.url)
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
        startAppLoad()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // JS가 먼저 처리한다: 게임 닫기 → 열린 시트 닫기 → 체크 하위 폴더 → 이전 탭 → 홈.
                // "true" 면 앱을 유지, "false"(홈 최상위)면 2초 안에 한 번 더 눌러야 종료한다.
                webView.evaluateJavascript("window.hnHandleBack ? window.hnHandleBack() : false") { result ->
                    if (result == "true") {
                        lastBackPressTime = 0L
                        return@evaluateJavascript
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressTime <= BACK_EXIT_WINDOW_MS) {
                        lastBackPressTime = 0L
                        finish()
                    } else {
                        lastBackPressTime = now
                        Toast.makeText(this@MainActivity, "한 번 더 누르면 종료돼요", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
    }

    // ===== 2027-01-02: 유튜브 자동 이어보기 저장소 (SharedPreferences "yt_resume_prefs") =====

    private fun ytResumePrefs() = getSharedPreferences(YT_RESUME_PREFS, Context.MODE_PRIVATE)

    private fun isSafeYtVideoId(videoId: String): Boolean {
        if (videoId.isEmpty() || videoId.length > 32) return false
        for (c in videoId) {
            if (!(c.isLetterOrDigit() || c == '-' || c == '_')) return false
        }
        return true
    }

    private fun formatYtTime(sec: Int): String {
        val s = if (sec < 0) 0 else sec
        return String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    /** 저장된 위치를 이어보기 시작 초로 쓸 수 있으면 그 초를, 아니면 0 (5초 미만 · 끝 5초 이내는 제외) */
    private fun savedYtResumeSec(videoId: String): Int {
        if (!isSafeYtVideoId(videoId)) return 0
        return try {
            val raw = ytResumePrefs().getString(videoId, null) ?: return 0
            val o = JSONObject(raw)
            val sec = o.optInt("sec", 0)
            val dur = o.optInt("dur", 0)
            if (sec < 5) return 0
            if (dur > 0 && sec >= dur - 5) return 0
            sec
        } catch (_: Exception) {
            0
        }
    }

    /** 재생 위치 저장. 완료(끝 5초 이내)면 삭제로 초기화, 5초 미만(0~4초)은 저장하지 않는다. */
    private fun saveYtResume(videoId: String, currentSec: Int, durationSec: Int) {
        if (!isSafeYtVideoId(videoId)) return
        val sec = if (currentSec < 0) 0 else currentSec
        val dur = if (durationSec > 0) durationSec else 0
        if (dur > 0 && sec >= dur - 5) {
            clearYtResume(videoId)
            return
        }
        if (sec < 5) return
        try {
            val obj = JSONObject()
                .put("sec", sec)
                .put("dur", dur)
                .put("updatedAt", System.currentTimeMillis())
            ytResumePrefs().edit().putString(videoId, obj.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun clearYtResume(videoId: String) {
        if (!isSafeYtVideoId(videoId)) return
        try {
            ytResumePrefs().edit().remove(videoId).apply()
        } catch (_: Exception) {
        }
    }

    /** renderYoutube() 용 이어보기 맵 JSON: {videoId: {sec, dur, updatedAt}} */
    private fun ytResumeMapJson(): String {
        return try {
            val out = JSONObject()
            val all = ytResumePrefs().all
            for ((k, v) in all) {
                if (!isSafeYtVideoId(k)) continue
                val raw = v as? String ?: continue
                try {
                    val o = JSONObject(raw)
                    val sec = o.optInt("sec", 0)
                    val dur = o.optInt("dur", 0)
                    if (sec < 5) continue
                    if (dur > 0 && sec >= dur - 5) continue
                    out.put(
                        k,
                        JSONObject()
                            .put("sec", sec)
                            .put("dur", dur)
                            .put("updatedAt", o.optLong("updatedAt", 0L))
                    )
                } catch (_: Exception) {
                }
            }
            out.toString()
        } catch (_: Exception) {
            "{}"
        }
    }

    /** 다이얼로그가 닫히거나 앱이 pause 될 때 마지막으로 보고된 위치를 확실히 저장한다. */
    private fun persistYoutubePosition() {
        val vid = ytResumeVideoId ?: return
        val sec = ytResumeLastSec
        if (sec < 0) return
        saveYtResume(vid, sec, ytResumeLastDur)
    }

    // ===== 2027-01-02: 인앱 OTA — 가상 https origin 제공 + 레거시 저장소 1회 이전 =====

    private fun otaPrefs() = getSharedPreferences(OTA_PREFS, Context.MODE_PRIVATE)

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.trim().split('.').mapNotNull { it.toIntOrNull() }
        val pb = b.trim().split('.').mapNotNull { it.toIntOrNull() }
        if (pa.isEmpty() || pb.isEmpty()) return 0
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /**
     * 새 APK 의 내장 버전이 예전 OTA 번들보다 최신이면, 낡은 OTA 번들을 내려놓고
     * 내장 assets 을 쓰게 한다. (기록은 localStorage 에 그대로 남는다)
     */
    private fun retireStaleOtaIfBuiltinNewer() {
        try {
            if (!hasOtaBundle()) return
            val saved = otaPrefs().getString(OTA_KEY_VERSION, "") ?: ""
            if (saved.isNotBlank() && compareVersions(OTA_BUILTIN_VERSION, saved) > 0) {
                synchronized(otaLock) {
                    deleteRecursively(otaDir())
                    deleteRecursively(File(filesDir, "ota_tmp"))
                    deleteRecursively(File(filesDir, "ota_old"))
                    otaPrefs().edit().remove(OTA_KEY_VERSION).apply()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun otaDir(): File = File(filesDir, "ota")

    private fun isAllowedOtaPath(relPath: String): Boolean {
        if (relPath.isEmpty() || relPath.length > 120) return false
        if (relPath.contains("..") || relPath.startsWith("/") || relPath.contains('\\')) return false
        return OTA_PATH_PATTERN.matches(relPath)
    }

    private fun hasOtaBundle(): Boolean = File(otaDir(), "index.html").isFile

    private fun currentOtaVersion(): String {
        if (!hasOtaBundle()) return OTA_BUILTIN_VERSION
        val saved = otaPrefs().getString(OTA_KEY_VERSION, OTA_BUILTIN_VERSION) ?: OTA_BUILTIN_VERSION
        if (saved.isBlank()) return OTA_BUILTIN_VERSION
        if (compareVersions(OTA_BUILTIN_VERSION, saved) > 0) return OTA_BUILTIN_VERSION
        return saved
    }

    private fun startAppLoad() {
        retireStaleOtaIfBuiltinNewer()
        if (otaPrefs().getBoolean(OTA_KEY_MIGRATED, false)) {
            webView.loadUrl(APP_INDEX_URL)
            return
        }
        // 설치 후 첫 실행: 예전 file:///android_asset 저장소(localStorage 전체)를 한 번 덤프해
        // 새 https origin 으로 옮긴다. (기록 100% 보존)
        legacyDelivered = false
        legacyDumpPhase = true
        webView.loadUrl(ASSET_BASE_URL + "index.html")
        webView.postDelayed({
            if (!legacyDelivered && !isFinishing && !isDestroyed) {
                // 덤프 응답이 없어도 앱은 열어 준다. (이전은 다음 실행에 다시 시도)
                legacyDumpPhase = false
                webView.loadUrl(APP_INDEX_URL)
            }
        }, 6000)
    }

    private fun loadAppAfterLegacyDump() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) webView.loadUrl(APP_INDEX_URL)
        }
    }

    private fun mimeFor(rel: String): String = when {
        rel.endsWith(".html", true) || rel.endsWith(".htm", true) -> "text/html"
        rel.endsWith(".woff2", true) -> "font/woff2"
        rel.endsWith(".woff", true) -> "font/woff"
        rel.endsWith(".png", true) -> "image/png"
        rel.endsWith(".svg", true) -> "image/svg+xml"
        rel.endsWith(".css", true) -> "text/css"
        rel.endsWith(".js", true) -> "application/javascript"
        else -> "application/octet-stream"
    }

    private fun notFoundResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain", "UTF-8", 404, "Not Found",
            mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun interceptAppRequest(uri: Uri?): WebResourceResponse? {
        val u = uri ?: return null
        if (u.scheme != "https" || u.host != APP_HOST) return null
        var rel = u.path ?: "/"
        while (rel.startsWith("/")) rel = rel.substring(1)
        if (rel.isEmpty()) rel = "index.html"
        if (rel.contains("..") || rel.contains('\\') || rel.length > 160 || !ASSET_REL_PATTERN.matches(rel)) {
            return notFoundResponse()
        }
        return try {
            // 1) OTA 로 받아 둔 HTML 이 있으면 같은 경로에 그 파일을 돌려준다
            if (isAllowedOtaPath(rel)) {
                val otaFile = File(otaDir(), rel)
                val base = otaDir().canonicalPath + File.separator
                if (otaFile.isFile && otaFile.length() > 0L && otaFile.canonicalPath.startsWith(base)) {
                    val headers = HashMap<String, String>()
                    headers["Cache-Control"] = "no-store, no-cache"
                    return WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, FileInputStream(otaFile))
                }
            }
            // 2) 없으면 APK 내장 assets 로 fallback
            val stream = try {
                assets.open(rel)
            } catch (_: Exception) {
                return notFoundResponse()
            }
            val mime = mimeFor(rel)
            val enc: String? = if (mime.startsWith("text/")) "UTF-8" else null
            val headers = HashMap<String, String>()
            headers["Cache-Control"] = "no-store, no-cache"
            WebResourceResponse(mime, enc, 200, "OK", headers, stream)
        } catch (_: Exception) {
            notFoundResponse()
        }
    }

    private fun deleteRecursively(target: File) {
        try {
            if (target.isDirectory) target.listFiles()?.forEach { deleteRecursively(it) }
            target.delete()
        } catch (_: Exception) {
        }
    }

    private fun emitOtaEvent(event: JSONObject) {
        val payload = event.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        runOnUiThread {
            try {
                webView.evaluateJavascript("window.onOtaEvent && window.onOtaEvent($payload);", null)
            } catch (_: Exception) {
            }
        }
    }

    private fun emitOtaError(message: String) {
        try {
            emitOtaEvent(JSONObject().put("status", "error").put("message", message))
        } catch (_: Exception) {
        }
    }

    private fun openHttp(urlStr: String, accept: String?): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = OTA_TIMEOUT_MS
        conn.readTimeout = OTA_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.useCaches = false
        conn.setRequestProperty("Cache-Control", "no-cache")
        if (accept != null) conn.setRequestProperty("Accept", accept)
        return conn
    }

    private fun httpGetText(urlStr: String): String {
        var conn: HttpURLConnection? = null
        var input: InputStream? = null
        try {
            conn = openHttp(urlStr, "application/json, text/plain, */*")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            input = conn.inputStream
            val bytes = input.readBytes()
            if (bytes.size > 512 * 1024) throw IOException("업데이트 정보가 너무 큼")
            return String(bytes, Charsets.UTF_8)
        } finally {
            try { input?.close() } catch (_: Exception) {}
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun downloadToFile(urlStr: String, outFile: File, expectedSha256: String) {
        var conn: HttpURLConnection? = null
        var input: InputStream? = null
        var output: FileOutputStream? = null
        try {
            conn = openHttp(urlStr, "*/*")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            outFile.parentFile?.mkdirs()
            input = conn.inputStream
            output = FileOutputStream(outFile)
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > OTA_MAX_FILE_BYTES) throw IOException("파일이 너무 큼")
                digest.update(buf, 0, n)
                output.write(buf, 0, n)
            }
            output.flush()
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!hex.equals(expectedSha256, ignoreCase = true)) throw IOException("체크섬 불일치")
        } finally {
            try { output?.close() } catch (_: Exception) {}
            try { input?.close() } catch (_: Exception) {}
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun performOtaUpdate() {
        emitOtaEvent(JSONObject().put("status", "checking"))
        val rawManifest = try {
            httpGetText(OTA_MANIFEST_URL + "?t=" + System.currentTimeMillis())
        } catch (e: Exception) {
            emitOtaError("인터넷 연결을 확인해 주세요 (" + (e.message ?: "네트워크 오류") + ")")
            return
        }
        val manifest = try {
            JSONObject(rawManifest)
        } catch (_: Exception) {
            emitOtaError("업데이트 정보를 읽지 못했어요.")
            return
        }
        val version = manifest.optString("version").trim()
        val note = manifest.optString("note").trim()
        val files = manifest.optJSONObject("files")
        if (version.isEmpty() || version.length > 40 || files == null || files.length() == 0) {
            emitOtaError("업데이트 정보가 올바르지 않아요.")
            return
        }
        // 1) 경로·URL·해시를 전부 먼저 검증한다 (하나라도 이상하면 아무것도 받지 않는다)
        val entries = ArrayList<Triple<String, String, String>>()
        val keys = files.keys()
        while (keys.hasNext()) {
            val rel = keys.next()
            if (!isAllowedOtaPath(rel)) {
                emitOtaError("허용되지 않은 파일 경로: " + rel)
                return
            }
            val item = files.optJSONObject(rel)
            if (item == null) {
                emitOtaError("업데이트 정보 형식이 올바르지 않아요: " + rel)
                return
            }
            val url = item.optString("url").trim()
            val sha = item.optString("sha256").trim().lowercase()
            if (!url.startsWith(OTA_URL_PREFIX) || url.contains("..") || !url.startsWith("https://")) {
                emitOtaError("허용되지 않은 주소: " + rel)
                return
            }
            if (!SHA256_PATTERN.matches(sha)) {
                emitOtaError("해시 값이 올바르지 않아요: " + rel)
                return
            }
            entries.add(Triple(rel, url, sha))
        }
        if (entries.none { it.first == "index.html" }) {
            emitOtaError("업데이트 정보에 index.html 이 없어요.")
            return
        }

        // 2) 이미 같은 버전이면 건너뛴다 (설치된 파일이 온전할 때만)
        val dir = otaDir()
        val installed = currentOtaVersion()
        if (version == installed) {
            val complete = !hasOtaBundle() || entries.all {
                val f = File(dir, it.first)
                f.isFile && f.length() > 0L
            }
            if (complete) {
                emitOtaEvent(JSONObject().put("status", "latest").put("version", version))
                return
            }
        }

        // 3) 임시 폴더에 전부 내려받고 SHA-256 전수 검증 (하나라도 실패하면 기존 앱은 손대지 않는다)
        val tmpDir = File(filesDir, "ota_tmp")
        deleteRecursively(tmpDir)
        if (!tmpDir.mkdirs()) {
            emitOtaError("저장 공간을 만들지 못했어요.")
            return
        }
        val baseTmp = tmpDir.canonicalPath + File.separator
        val total = entries.size
        entries.forEachIndexed { idx, (rel, url, sha) ->
            emitOtaEvent(
                JSONObject().put("status", "progress").put("done", idx).put("total", total).put("name", rel)
            )
            val target = File(tmpDir, rel)
            if (!target.canonicalPath.startsWith(baseTmp)) {
                deleteRecursively(tmpDir)
                emitOtaError("허용되지 않은 경로: " + rel)
                return
            }
            try {
                downloadToFile(url, target, sha)
            } catch (e: Exception) {
                deleteRecursively(tmpDir)
                emitOtaError("내려받기 실패 (" + rel + "): " + (e.message ?: "오류"))
                return
            }
        }

        // 4) 원자적 교체: 기존 ota → ota_old 백업, ota_tmp → ota, 성공하면 백업 삭제
        val oldDir = File(filesDir, "ota_old")
        deleteRecursively(oldDir)
        try {
            if (dir.exists() && !dir.renameTo(oldDir)) throw IOException("기존 폴더를 옮기지 못했어요")
            if (!tmpDir.renameTo(dir)) {
                if (oldDir.exists()) oldDir.renameTo(dir)
                throw IOException("새 폴더를 적용하지 못했어요")
            }
            deleteRecursively(oldDir)
        } catch (e: Exception) {
            deleteRecursively(tmpDir)
            emitOtaError("업데이트 적용 실패: " + (e.message ?: "오류"))
            return
        }
        otaPrefs().edit().putString(OTA_KEY_VERSION, version).apply()
        emitOtaEvent(JSONObject().put("status", "updated").put("version", version).put("note", note))
    }

    private fun openYoutubeApp(videoId: String, startSec: Int = 0) {
        val t = if (startSec >= 5) startSec else 0
        val watchUrl = if (t > 0) {
            "https://m.youtube.com/watch?v=$videoId&t=${t}s"
        } else {
            "https://www.youtube.com/watch?v=$videoId"
        }
        try {
            // Android App Links(https://www.youtube.com/watch...) → 유튜브 앱(없으면 브라우저)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)))
        } catch (_: Exception) {
            try {
                val fallback = if (t > 0) "https://www.youtube.com/watch?v=$videoId&t=${t}s" else "https://m.youtube.com/watch?v=$videoId"
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)))
            } catch (_: Exception) {
                // 열 수 있는 앱이 없으면 무시
            }
        }
    }

    /** 유튜브 플레이어 Dialog WebView 안의 IFrame Player API → 네이티브 저장소 브리지 */
    private inner class YtPlayerBridge(private val dialogVideoId: String) {
        @JavascriptInterface
        fun savePosition(videoId: String, currentSec: Double, durationSec: Double) {
            val vid = if (isSafeYtVideoId(videoId)) videoId else dialogVideoId
            if (vid != dialogVideoId) return
            val sec = if (currentSec.isFinite() && currentSec > 0) currentSec.toInt() else 0
            val dur = if (durationSec.isFinite() && durationSec > 0) durationSec.toInt() else 0
            if (ytResumeVideoId == vid) {
                ytResumeLastSec = sec
                ytResumeLastDur = dur
            }
            saveYtResume(vid, sec, dur)
        }

        @JavascriptInterface
        fun clearPosition(videoId: String) {
            val vid = if (isSafeYtVideoId(videoId)) videoId else dialogVideoId
            if (vid != dialogVideoId) return
            clearYtResume(vid)
            if (ytResumeVideoId == vid) {
                ytResumeLastSec = -1
                ytResumeLastDur = 0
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

        // 이어보기: 저장된 위치(>=5초, 끝 5초 이내 제외)가 있으면 그 초부터 시작
        val startSec = savedYtResumeSec(videoId)
        ytResumeVideoId = videoId
        ytResumeLastSec = -1
        ytResumeLastDur = 0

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
            setOnClickListener {
                val nowSec = if (ytResumeVideoId == videoId && ytResumeLastSec >= 5) ytResumeLastSec else startSec
                openYoutubeApp(videoId, nowSec)
            }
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

        // 이어보기 안내 줄: "⏱ 이어보기 MM:SS부터" + [처음부터]
        val playerRef = arrayOfNulls<WebView>(1)
        val resumeStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF12161C.toInt())
            setPadding(dp(12), dp(4), dp(8), dp(4))
            visibility = if (startSec >= 5) View.VISIBLE else View.GONE
        }
        val resumeText = TextView(this).apply {
            text = "⏱ 이어보기 " + formatYtTime(startSec) + "부터"
            setTextColor(0xFFBFD8FF.toInt())
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val restartBtn = barButton("처음부터", 11f).apply {
            minimumHeight = dp(32)
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
            setOnClickListener {
                clearYtResume(videoId)
                if (ytResumeVideoId == videoId) {
                    ytResumeLastSec = -1
                    ytResumeLastDur = 0
                }
                resumeStrip.visibility = View.GONE
                try {
                    playerRef[0]?.evaluateJavascript("window.__ytRestart && window.__ytRestart();", null)
                } catch (_: Exception) {
                }
            }
        }
        resumeStrip.addView(resumeText)
        resumeStrip.addView(restartBtn)
        content.addView(resumeStrip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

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
        playerRef[0] = playerWeb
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
        val embedUrl = "https://www.youtube-nocookie.com/embed/$videoId?autoplay=1&rel=0&playsinline=1" +
            (if (startSec >= 5) "&start=$startSec" else "")
        val apiStart = if (startSec >= 5) startSec else 0
        // YouTube IFrame Player API 기반 재생 (3초마다 위치 보고 · 일시정지/완료/닫기 시 저장·초기화).
        // 스크립트 로드 실패·onReady 타임아웃 시에는 같은 위치(start=)의 단순 iframe 으로 폴백해 재생이 막히지 않는다.
        val embedHtml = """
            <!DOCTYPE html><html lang="ko"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0">
            <style>html,body{margin:0;padding:0;height:100%;background:#000;overflow:hidden}#ytplayer{position:fixed;inset:0;width:100%;height:100%;border:0;display:block}#ytfallback{position:fixed;inset:0;width:100%;height:100%;border:0;display:none}</style>
            </head><body>
            <div id="ytplayer"></div>
            <iframe id="ytfallback" src="about:blank" referrerpolicy="strict-origin-when-cross-origin" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share; fullscreen" allowfullscreen></iframe>
            <script>
            (function(){
              var VIDEO_ID = "__VIDEO_ID__";
              var START_SEC = __START_SEC__;
              var FALLBACK_BASE = "__FALLBACK_BASE__";
              var FALLBACK_URL = "__FALLBACK_URL__";
              var apiFailed = false, ready = false, player = null, tick = null;
              var lastSec = START_SEC, lastDur = 0, playState = -1;
              function br() { try { return window.HaruYtBridge || null; } catch (e) { return null; } }
              function report() {
                if (apiFailed || !player) return;
                try {
                  var t = Number(player.getCurrentTime());
                  var d = Number(player.getDuration());
                  if (isFinite(t) && t >= 0) lastSec = t;
                  if (isFinite(d) && d > 0) lastDur = d;
                  var b = br();
                  if (b && typeof b.savePosition === 'function') b.savePosition(VIDEO_ID, lastSec, lastDur);
                } catch (e) {}
              }
              function clearSaved() {
                if (apiFailed) return;
                lastSec = 0; lastDur = 0;
                var b = br();
                try { if (b && typeof b.clearPosition === 'function') b.clearPosition(VIDEO_ID); } catch (e) {}
              }
              function useFallback() {
                if (apiFailed) return;
                apiFailed = true;
                try { if (tick) clearInterval(tick); } catch (e) {}
                try { if (player && typeof player.destroy === 'function') player.destroy(); } catch (e) {}
                player = null;
                var host = document.getElementById('ytplayer');
                if (host) { host.style.display = 'none'; host.innerHTML = ''; }
                var fb = document.getElementById('ytfallback');
                if (fb) { fb.src = FALLBACK_URL; fb.style.display = 'block'; }
              }
              window.__ytSaveNow = function () { report(); };
              window.__ytRestart = function () {
                lastSec = 0; lastDur = 0;
                var b = br();
                try { if (b && typeof b.clearPosition === 'function') b.clearPosition(VIDEO_ID); } catch (e) {}
                if (apiFailed) {
                  var fb = document.getElementById('ytfallback');
                  if (fb) fb.src = FALLBACK_BASE + '&r=' + Date.now();
                  return;
                }
                try { if (player && typeof player.seekTo === 'function') player.seekTo(0, true); } catch (e) {}
                try { if (player && playState !== 1 && typeof player.playVideo === 'function') player.playVideo(); } catch (e) {}
              };
              window.onYouTubeIframeAPIReady = function () {
                try {
                  player = new YT.Player('ytplayer', {
                    width: '100%', height: '100%',
                    videoId: VIDEO_ID,
                    host: 'https://www.youtube-nocookie.com',
                    playerVars: {
                      autoplay: 1, rel: 0, playsinline: 1, enablejsapi: 1,
                      origin: 'https://www.youtube-nocookie.com',
                      start: START_SEC >= 5 ? START_SEC : 0
                    },
                    events: {
                      onReady: function (ev) {
                        ready = true;
                        try { if (tick) clearInterval(tick); tick = setInterval(function () { if (playState === 1) report(); }, 3000); } catch (e) {}
                        try { if (START_SEC >= 5 && typeof ev.target.seekTo === 'function') ev.target.seekTo(START_SEC, true); } catch (e) {}
                        try { if (typeof ev.target.playVideo === 'function') ev.target.playVideo(); } catch (e) {}
                      },
                      onStateChange: function (ev) {
                        playState = ev.data;
                        try {
                          if (ev.data === YT.PlayerState.ENDED) clearSaved();
                          else if (ev.data === YT.PlayerState.PAUSED || ev.data === YT.PlayerState.BUFFERING || ev.data === YT.PlayerState.CUED || ev.data === YT.PlayerState.UNSTARTED) report();
                        } catch (e) {}
                      }
                    }
                  });
                } catch (e) { useFallback(); }
              };
              (function loadApi() {
                var s = document.createElement('script');
                s.src = 'https://www.youtube.com/iframe_api';
                s.async = true;
                s.onerror = function () { useFallback(); };
                document.head.appendChild(s);
                setTimeout(function () { if (!ready) useFallback(); }, 8000);
                document.addEventListener('visibilitychange', function () { if (document.hidden) report(); });
                window.addEventListener('pagehide', function () { report(); });
                window.addEventListener('beforeunload', function () { report(); });
              })();
            })();
            </script></body></html>
        """.trimIndent()
            .replace("__VIDEO_ID__", videoId)
            .replace("__START_SEC__", apiStart.toString())
            .replace("__FALLBACK_BASE__", "https://www.youtube-nocookie.com/embed/$videoId?autoplay=1&rel=0&playsinline=1")
            .replace("__FALLBACK_URL__", embedUrl)
        playerWeb.addJavascriptInterface(YtPlayerBridge(videoId), "HaruYtBridge")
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
            // 마지막으로 보고된 재생 위치를 확실히 저장 (닫기·뒤로가기 공통)
            try {
                persistYoutubePosition()
            } catch (_: Exception) {
            }
            if (ytResumeVideoId == videoId) {
                ytResumeVideoId = null
                ytResumeLastSec = -1
                ytResumeLastDur = 0
            }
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
            // 메인 화면의 이어보기 배지 갱신 (다 봤어요/끝까지 봄 → 배지 사라짐)
            try {
                webView.evaluateJavascript("window.hnRefreshYoutubeResume && window.hnRefreshYoutubeResume();", null)
            } catch (_: Exception) {
            }
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setBackgroundDrawableResource(android.R.color.black)
        }
    }

    private inner class WidgetBridge(private val context: Context) {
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

        /** 유튜브 이어보기 맵: {videoId: {sec, dur, updatedAt}} JSON */
        @JavascriptInterface
        fun getYoutubeResumeMap(): String {
            val act = context as? MainActivity ?: return "{}"
            return act.ytResumeMapJson()
        }

        /** 영상 하나의 저장된 이어보기 위치 삭제 (다 봤어요 ✓ · 영상 삭제 시) */
        @JavascriptInterface
        fun clearYoutubeResume(videoId: String) {
            val act = context as? MainActivity ?: return
            act.clearYtResume(videoId.trim())
        }

        // ===== 2027-01-02: 인앱 OTA =====

        /** 현재 화면 번들 버전 정보: { version, builtIn, hasOta } */
        @JavascriptInterface
        fun getOtaInfo(): String {
            return try {
                JSONObject()
                    .put("version", currentOtaVersion())
                    .put("builtIn", OTA_BUILTIN_VERSION)
                    .put("hasOta", hasOtaBundle())
                    .toString()
            } catch (_: Exception) {
                "{}"
            }
        }

        /** 업데이트 확인 → 모두 내려받아 SHA-256 검증 → 원자적 교체. 결과는 window.onOtaEvent(...) 로 전달 */
        @JavascriptInterface
        fun checkAndUpdateOta() {
            synchronized(otaLock) {
                if (otaRunning) return
                otaRunning = true
            }
            Thread {
                try {
                    performOtaUpdate()
                } catch (e: Exception) {
                    emitOtaError("업데이트 중 오류: " + (e.message ?: "알 수 없음"))
                } finally {
                    synchronized(otaLock) { otaRunning = false }
                }
            }.start()
        }

        /** 내장 버전으로 복구: ota 폴더 삭제 + 버전 초기화 (기록은 그대로) */
        @JavascriptInterface
        fun resetOta(): Boolean {
            return try {
                synchronized(otaLock) {
                    deleteRecursively(otaDir())
                    deleteRecursively(File(filesDir, "ota_tmp"))
                    deleteRecursively(File(filesDir, "ota_old"))
                    otaPrefs().edit().remove(OTA_KEY_VERSION).apply()
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        // ===== 2027-01-02: 예전 file:// 저장소를 새 https origin 으로 1회 이전 =====

        @JavascriptInterface
        fun isLegacyDumpMode(): Boolean = legacyDumpPhase

        @JavascriptInterface
        fun deliverLegacyStorage(json: String) {
            legacyDumpPhase = false
            try {
                File(filesDir, "legacy_storage.json").writeText(json, Charsets.UTF_8)
                otaPrefs().edit().putBoolean(OTA_KEY_PENDING, true).apply()
            } catch (_: Exception) {
                try {
                    // 덤프 저장 실패 시엔 이전을 포기하고 바로 새 페이지를 연다 (기존 원본은 그대로 남음)
                    otaPrefs().edit().putBoolean(OTA_KEY_MIGRATED, true).apply()
                } catch (_: Exception) {
                }
            }
            legacyDelivered = true
            loadAppAfterLegacyDump()
        }

        @JavascriptInterface
        fun takeLegacyStorage(): String {
            return try {
                if (!otaPrefs().getBoolean(OTA_KEY_PENDING, false)) return ""
                val file = File(filesDir, "legacy_storage.json")
                if (!file.isFile) return "{}"
                file.readText(Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        @Suppress("UNUSED_PARAMETER")
        fun confirmLegacyApplied(count: Int) {
            try {
                otaPrefs().edit()
                    .putBoolean(OTA_KEY_MIGRATED, true)
                    .putBoolean(OTA_KEY_PENDING, false)
                    .apply()
                File(filesDir, "legacy_storage.json").delete()
            } catch (_: Exception) {
            }
        }
    }
}
