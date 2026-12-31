package com.player.tv

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.FileOutputStream
import java.util.Locale

/**
 * 主 Activity：全屏 WebView 加载 TV 页面，适配电视遥控器操作。
 *
 * 启动策略（重构后）：
 * 1. 先启动本地 HTTP 服务并加载内置离线页面，杜绝服务器不可达时的黑屏；
 * 2. 后台并发探测 PC 服务候选地址，可达则切换为远程页面（功能完整）；
 * 3. 不可达则停留在离线页面，可浏览/播放本地缓存与导入文件，并可随时重试连接。
 *
 * 遥控器：方向键/确定键交给页面处理，菜单键打开功能菜单，返回键层级返回。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var customViewContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var prefs: SharedPreferences

    /** 本地离线服务：提供离线页面、本地文件、上传与缓存能力 */
    private lateinit var localServer: LocalServer
    /** 远程目录自动同步管理器：连上服务器后把指定目录增量同步到电视本地 */
    private lateinit var syncManager: SyncManager
    /** 系统语音合成引擎：电视 WebView 常无语音引擎，用来朗读英文单词 */
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    /** 本地服务根地址，如 http://127.0.0.1:18080 */
    private var localBase = ""
    /** 探测到的可用远程服务器地址，空表示当前不可用 */
    @Volatile
    private var remoteBase = ""
    /** 页面是否已加载完成（用于判断遥控器按键是否转发给页面） */
    @Volatile
    private var pageReady = false
    /** 是否正在回退到离线页面，避免重复触发 */
    @Volatile
    private var fallingBack = false

    /** 主线程 Handler：用于确定键长按计时 */
    private val handler = Handler(Looper.getMainLooper())
    /** 长按确定键是否已触发，避免抬手时重复触发短按 */
    private var okLongFired = false
    /** 长按确定键到点后的动作：通知页面执行「设为默认文件夹 / 删除」，由页面决定语义 */
    private val okLongRunnable = Runnable {
        okLongFired = true
        callTvKey("center-long")
    }

    /**
     * 系统文件选择器：把 U 盘/外接存储中的文件导入到电视应用存储。
     * 注册必须早于 Activity 进入 Started 状态，因此作为属性初始化。
     */
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> handleImported(uris) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        applyFullscreen()
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }
        customViewContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }
        root.addView(webView)
        root.addView(customViewContainer)
        setContentView(root)

        setupWebView()

        // 先启动本地服务，保证任何情况下都有页面可加载
        localServer = LocalServer(applicationContext)
        val port = localServer.start()
        localBase = if (port > 0) "http://127.0.0.1:$port" else ""
        syncManager = SyncManager(applicationContext, localServer) { msg ->
            runOnUiThread { toast(msg) }
        }
        // 初始化系统 TTS，供游戏页朗读英文单词（WebView 自带 speechSynthesis 在电视上常无声）
        tts = TextToSpeech(applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            Log.i(TAG, "tts init status=$status")
        }
        // 请求音频焦点，避免电视上媒体播放被系统或其它应用静音抢占
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            am.requestAudioFocus(
                null,
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.AUDIOFOCUS_GAIN
            )
        } catch (e: Exception) {
            Log.w(TAG, "audio focus failed: ${e.message}")
        }
        webView.addJavascriptInterface(Bridge(), "TVNative")

        val candidates = loadCandidates()
        // 先显示入口首页（方格图标），服务器探测结果只更新首页状态，由用户选择功能
        if (localBase.isNotBlank()) loadHomePage()
        if (candidates.isEmpty()) {
            showServerConfigDialog(initial = true)
        } else {
            probeAndUpdateHome(candidates)
        }
    }

    /**
     * 读取候选服务器地址列表并规范化。
     * 用户保存的地址优先，同时始终附加内置地址（局域网 + Tailscale）作为兜底，
     * 这样老配置升级后无需重新输入，PC 换网络时也能自动切到 Tailscale 地址。
     */
    private fun loadCandidates(): List<String> {
        val multi = prefs.getString(KEY_URLS, "") ?: ""
        val raw: List<String> = if (multi.isNotBlank()) {
            multi.split("\n")
        } else {
            listOfNotNull(prefs.getString(KEY_URL, null))
        }
        val saved = raw.mapNotNull { normalizeBase(it) }.distinct()
        val builtin = listOfNotNull(LAN_URL, TAILSCALE_URL).mapNotNull { normalizeBase(it) }
        return (saved + builtin).distinct()
    }

    /**
     * 把用户输入的服务器地址规范化为 http(s)://host:port。
     * 允许用户只输入 IP 或带路径/token 的完整链接，统一转换后便于探测。
     */
    private fun normalizeBase(raw: String): String? {
        val t = raw.trim().trimEnd('/')
        if (t.isBlank()) return null
        val withScheme = if (t.startsWith("http://") || t.startsWith("https://")) t else "http://$t"
        return try {
            val u = java.net.URI(withScheme)
            val host = u.host ?: return null
            val scheme = u.scheme ?: "http"
            val port = if (u.port > 0) u.port else if (scheme == "https") 443 else 8000
            "$scheme://$host:$port"
        } catch (e: Exception) {
            null
        }
    }

    /** 探测单个候选地址：请求无需令牌的 /api/ping，2 秒内返回本服务标识即视为可用 */
    private fun pingServer(base: String): Boolean {
        return try {
            val conn = java.net.URL("$base/api/ping").openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = PROBE_TIMEOUT_MS
            conn.readTimeout = PROBE_TIMEOUT_MS
            conn.requestMethod = "GET"
            val code = conn.responseCode
            val body = if (code == 200) conn.inputStream.bufferedReader().use { it.readText() } else ""
            conn.disconnect()
            val ok = code == 200 && body.contains("online-viewer")
            Log.i(TAG, "ping $base -> code=$code ok=$ok")
            ok
        } catch (e: Exception) {
            Log.w(TAG, "ping $base failed: ${e.message}")
            false
        }
    }

    /**
     * 按顺序探测候选地址（局域网优先），用第一个可用地址加载远程页面。
     * 全部不可达时：若当前停在离线页则尝试自愈（拉起 Tailscale），否则回退离线页。
     */
    private fun startWithCandidates(candidates: List<String>, fromLocalPage: Boolean = false) {
        Thread {
            val found = candidates.firstOrNull { pingServer(it) }
            runOnUiThread {
                if (found != null) {
                    loadServer(found)
                } else if (fromLocalPage) {
                    autoStartTailscale(candidates)
                } else {
                    toast("服务器不可达，已进入离线模式")
                    loadLocalPage()
                }
            }
        }.start()
    }

    /** 判断系统当前是否存在已启用的 VPN 连接（即 Tailscale 是否在运行） */
    private fun isVpnActive(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.allNetworks.any { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 所有候选地址都不可达时的自愈逻辑：
     * 若系统没有活动的 VPN 且已安装 Tailscale，则拉起 Tailscale 应用让用户开启连接，
     * 并在 RETRY_DELAY_MS 后自动重试探测。仍失败则停留在离线页面（不再黑屏）。
     * 注意：Android 不允许第三方应用直接开启他人 VPN，因此只能拉起应用由用户确认开关。
     */
    private fun autoStartTailscale(candidates: List<String>) {
        val inst = packageManager.getLaunchIntentForPackage(TAILSCALE_PKG)
        val started = if (!isVpnActive() && inst != null) {
            inst.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(inst)
            toast("检测到 Tailscale 未连接，已为你打开，请按确定开启连接")
            true
        } else {
            false
        }
        if (!started) {
            toast("未探测到服务器，可离线使用")
            notifyHomeServerState(false)
            return
        }
        handler.postDelayed({
            Thread {
                val found = candidates.firstOrNull { pingServer(it) }
                runOnUiThread {
                    if (found != null) {
                        remoteBase = found
                        notifyHomeServerState(true)
                    } else {
                        remoteBase = ""
                        toast("仍未连接，可离线使用，随时按菜单键重试")
                        notifyHomeServerState(false)
                    }
                }
            }.start()
        }, RETRY_DELAY_MS)
    }

    /** 应用全屏 + 隐藏状态栏/导航栏，Android 11+ 用 setDecorFitsSystemWindows */
    private fun applyFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
    }

    /** 配置 WebView：开启 JS、宽视口、自动缩放、文件访问等 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                url?.let { view?.loadUrl(it) }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                fallingBack = false
                // 页面内部自行管理导航，清空 WebView 历史避免返回键在旧页面间循环
                view?.clearHistory()
                // 回到入口首页时同步服务器连接状态
                if (isHomePage()) notifyHomeServerState(remoteBase.isNotBlank())
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    fallbackToLocal(request.url.toString())
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                super.onReceivedError(view, errorCode, description, failingUrl)
                // Android 6 以下没有 WebResourceRequest，用主页面地址判断
                if (failingUrl != null && failingUrl == webView.url) {
                    fallbackToLocal(failingUrl)
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                customView?.let { (it.parent as? ViewGroup)?.removeView(it) }
                customView = view
                customViewCallback = callback
                customViewContainer.addView(view)
                customViewContainer.visibility = View.VISIBLE
                webView.visibility = View.GONE
            }

            override fun onHideCustomView() {
                customViewCallback?.onCustomViewHidden()
                customViewContainer.removeAllViews()
                customViewContainer.visibility = View.GONE
                customView = null
                customViewCallback = null
                webView.visibility = View.VISIBLE
            }
        }
    }

    /**
     * 远程页面加载失败时回退到本地离线页面。
     * 本地服务页面不会失败，因此用 fallingBack 防重入。
     */
    private fun fallbackToLocal(failingUrl: String) {
        if (fallingBack || failingUrl.startsWith("http://127.0.0.1:")) return
        fallingBack = true
        Log.w(TAG, "main frame error: $failingUrl")
        runOnUiThread {
            toast("连接服务器失败，已切换到离线模式")
            loadLocalPage()
        }
    }

    /** 加载本地入口首页（方格图标功能入口） */
    private fun loadHomePage() {
        if (localBase.isBlank()) {
            toast("本地服务启动失败，请重启应用")
            return
        }
        pageReady = false
        webView.loadUrl("$localBase/")
    }

    /** 判断当前是否停留在入口首页 */
    private fun isHomePage(): Boolean {
        val u = webView.url ?: return false
        if (localBase.isBlank()) return false
        return u == "$localBase/" || u == localBase
    }

    /**
     * 后台探测服务器，结果只更新首页状态徽标，不自动跳转页面。
     * 用户点「看视频」时才按状态进入远程页面或本地离线页面。
     */
    private fun probeAndUpdateHome(candidates: List<String>) {
        Thread {
            val found = candidates.firstOrNull { pingServer(it) }
            runOnUiThread {
                remoteBase = found ?: ""
                notifyHomeServerState(found != null)
                if (found == null) autoStartTailscale(candidates)
            }
        }.start()
    }

    /** 把连接状态推送给首页，更新「已连接电脑 / 离线模式」徽标 */
    private fun notifyHomeServerState(ok: Boolean) {
        if (pageReady) {
            webView.evaluateJavascript("window.setServerState && window.setServerState($ok)", null)
        }
    }

    /** 加载本地内置的离线文件页面（可带 connecting 参数显示「正在连接」状态） */
    private fun loadLocalPage(connecting: Boolean = false) {
        if (localBase.isBlank()) {
            toast("本地服务启动失败，请重启应用")
            return
        }
        pageReady = false
        val q = if (connecting) "?connecting=1" else ""
        webView.loadUrl("$localBase/files$q")
    }

    /** 加载服务器地址的 TV 页面，自动拼接已保存的 token */
    private fun loadServer(baseUrl: String) {
        val clean = baseUrl.trim().trimEnd('/')
        remoteBase = clean
        val token = prefs.getString(KEY_TOKEN, "") ?: ""
        val sep = if (clean.contains("?")) "&" else "?"
        val url = if (clean.contains("/tv")) clean else "$clean/tv"
        val full = if (token.isNotBlank()) "$url${sep}token=$token" else url
        // 附加时间戳，避免电视 WebView 使用旧缓存页面
        val bust = if (full.contains("?")) "&_t=" else "?_t="
        pageReady = false
        // 连接成功即触发远程目录自动同步（后台增量，失败不影响浏览）
        if (token.isNotBlank()) syncManager.start(clean, token)
        Log.i(TAG, "loadServer: $full")
        webView.loadUrl("$full$bust${System.currentTimeMillis()}")
    }

    /**
     * 用密码依次尝试候选地址登录，第一个成功的地址会被保存并加载。
     * 这样配置里同时填了局域网和 Tailscale 地址时，当前网络下不可达的地址会被自动跳过。
     */
    private fun loginWithCandidates(candidates: List<String>, password: String) {
        Thread {
            var lastCode = -1
            var lastError: String? = null
            for (clean in candidates) {
                try {
                    val conn = java.net.URL("$clean/api/login").openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.doOutput = true
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000
                    val body = """{"password":${JSONObject.quote(password)}}"""
                    conn.outputStream.use { it.write(body.toByteArray()) }
                    val code = conn.responseCode
                    val text = if (code in 200..299) {
                        conn.inputStream.bufferedReader().use { it.readText() }
                    } else {
                        conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    }
                    lastCode = code
                    if (code == 200) {
                        val token = JSONObject(text).optString("token", "")
                        if (token.isNotBlank()) {
                            // 登录成功的地址排到候选列表首位，其余候选（如 Tailscale 地址）保留以便自动切换
                            val merged = (listOf(clean) + candidates + loadCandidates())
                                .mapNotNull { normalizeBase(it) }.distinct()
                            prefs.edit()
                                .putString(KEY_URLS, merged.joinToString("\n"))
                                .putString(KEY_URL, clean)
                                .putString(KEY_TOKEN, token)
                                .apply()
                            runOnUiThread { loadServer(clean) }
                            return@Thread
                        }
                    }
                } catch (e: Exception) {
                    lastError = e.message
                }
            }
            runOnUiThread {
                val msg = if (lastCode > 0) "密码错误或服务器拒绝（$lastCode）"
                else "连接服务器失败：${lastError ?: "网络不可达"}"
                toast(msg)
                showServerConfigDialog(initial = false)
            }
        }.start()
    }

    /** 弹出服务器地址 + 密码配置对话框 */
    private fun showServerConfigDialog(initial: Boolean) {
        val ctx = this
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }
        val tip = TextView(ctx).apply {
            text = "请输入服务器地址和密码\n可填多个地址（每行一个），启动时自动选可用的\n例如 http://192.168.3.20:8000"
            textSize = 14f
            setTextColor(Color.parseColor("#cfd5e1"))
            setPadding(0, 0, 0, 16)
        }
        val urlInput = EditText(ctx).apply {
            // 首次使用时预填局域网地址 + Tailscale 固定地址（如有），避免电视遥控器逐字输入
            val saved = prefs.getString(KEY_URLS, "") ?: ""
            setText(if (saved.isNotBlank()) saved else listOfNotNull(LAN_URL, TAILSCALE_URL).joinToString("\n"))
            hint = LAN_URL
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#5a6478"))
            setBackgroundColor(Color.parseColor("#1b212e"))
            setPadding(32, 24, 32, 24)
            minLines = 2
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val pwdLabel = TextView(ctx).apply {
            text = "访问密码"
            textSize = 13f
            setTextColor(Color.parseColor("#8b94a7"))
            setPadding(0, 20, 0, 8)
        }
        val pwdInput = EditText(ctx).apply {
            hint = "密码"
            // 电视遥控器输入不便，首次使用预填默认密码，直接确定即可
            val savedPwd = prefs.getString(KEY_PWD, "") ?: ""
            setText(if (savedPwd.isNotBlank()) savedPwd else DEFAULT_PASSWORD)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#5a6478"))
            setBackgroundColor(Color.parseColor("#1b212e"))
            setPadding(32, 24, 32, 24)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(tip)
        container.addView(urlInput)
        container.addView(pwdLabel)
        container.addView(pwdInput)

        val dialog = AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(if (initial) "配置服务器" else "重新配置服务器")
            .setView(container)
            .setCancelable(initial)
            .setPositiveButton("确定") { _, _ ->
                val urls = urlInput.text.toString().split("\n")
                    .mapNotNull { normalizeBase(it) }.distinct()
                val pwd = pwdInput.text.toString()
                if (urls.isEmpty()) {
                    toast("地址不能为空")
                    showServerConfigDialog(initial)
                } else {
                    // 记住密码，并按顺序尝试每个地址登录
                    prefs.edit().putString(KEY_PWD, pwd).apply()
                    loginWithCandidates(urls, pwd)
                }
            }
            .setNegativeButton(if (initial) "离线使用" else "取消") { d, _ ->
                if (initial) {
                    loadLocalPage()
                } else {
                    d.dismiss()
                }
            }
            .create()
        dialog.show()
    }

    /** 菜单键：打开功能菜单（返回入口 / 重连 / 本地文件 / 导入 / 配置） */
    private fun showMenuDialog() {
        val items = arrayOf("返回入口首页", "重新连接服务器", "打开本地文件（离线）", "从 U 盘导入文件", "配置服务器地址")
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("菜单")
            .setItems(items) { d, which ->
                when (which) {
                    0 -> loadHomePage()
                    1 -> retryRemoteInternal()
                    2 -> loadLocalPage()
                    3 -> pickFiles()
                    4 -> showServerConfigDialog(initial = false)
                }
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 重新探测服务器地址：首页只更新状态，其它页面成功后直接进入远程文件页 */
    private fun retryRemoteInternal() {
        val candidates = loadCandidates()
        if (candidates.isEmpty()) {
            showServerConfigDialog(initial = false)
            return
        }
        toast("正在连接服务器…")
        if (isHomePage()) {
            probeAndUpdateHome(candidates)
        } else {
            startWithCandidates(candidates, fromLocalPage = false)
        }
    }

    /** 打开系统文件选择器批量导入文件 */
    private fun pickFiles() {
        try {
            importLauncher.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            toast("无法打开文件选择器")
        }
    }

    /**
     * 把文件选择器返回的 Uri 复制到应用存储的「我的文件」目录。
     * 复制完成后刷新离线页面列表。
     */
    private fun handleImported(uris: List<Uri>?) {
        if (uris.isNullOrEmpty()) return
        toast("正在导入 ${uris.size} 个文件…")
        Thread {
            var ok = 0
            for (u in uris) {
                try {
                    val name = queryDisplayName(u) ?: ("import_" + System.currentTimeMillis())
                    val target = localServer.uniqueMediaFile(name)
                    contentResolver.openInputStream(u)?.use { input ->
                        FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
                    } ?: continue
                    ok++
                } catch (e: Exception) {
                    Log.w("MainActivity", "import failed: ${e.message}")
                }
            }
            val count = ok
            runOnUiThread {
                toast("已导入 $count 个文件")
                webView.evaluateJavascript("window.tvRefresh && window.tvRefresh()", null)
            }
        }.start()
    }

    /** 查询内容 Uri 的显示文件名 */
    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 判断当前 WebView 是否停留在本地离线页面 */
    private fun isLocalPage(): Boolean {
        return localBase.isNotBlank() && (webView.url?.startsWith(localBase) == true)
    }

    /** 按键处理：遥控器方向键交给页面脚本处理，返回键优先页面回退；确定键区分短按/长按 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 菜单键 → 打开功能菜单
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
            showMenuDialog()
            return true
        }
        // 只有 TV 页面加载完成后才转发按键，避免配置对话框/加载中出现误触
        val isTvPage = pageReady && (isLocalPage() || webView.url?.contains("/tv") == true)
        if (isTvPage) {
            // 确定键：短按=打开；按住超过 LONG_PRESS_MS=设为默认打开文件夹/删除
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (event.repeatCount == 0) {
                            if (event.flags and KeyEvent.FLAG_LONG_PRESS != 0) {
                                // 部分遥控器/调试注入会直接在按下事件里标记长按
                                okLongFired = true
                                callTvKey("center-long")
                            } else {
                                okLongFired = false
                                handler.removeCallbacks(okLongRunnable)
                                handler.postDelayed(okLongRunnable, LONG_PRESS_MS)
                            }
                        } else if (!okLongFired) {
                            // 系统在按住超过长按时限后会持续补发重复按下事件
                            okLongFired = true
                            handler.removeCallbacks(okLongRunnable)
                            callTvKey("center-long")
                        }
                        return true
                    }
                    KeyEvent.ACTION_UP -> {
                        handler.removeCallbacks(okLongRunnable)
                        // 长按已触发过就不再触发短按，避免抬手时误打开文件夹
                        if (!okLongFired) callTvKey("center")
                        okLongFired = false
                        return true
                    }
                }
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                val dir = when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> "left"
                    KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
                    KeyEvent.KEYCODE_DPAD_UP -> "up"
                    KeyEvent.KEYCODE_DPAD_DOWN -> "down"
                    else -> null
                }
                if (dir != null) {
                    callTvKey(dir)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** 调用页面注入的 window.tvKey，把遥控器按键语义交给 H5 处理 */
    private fun callTvKey(dir: String) {
        webView.evaluateJavascript("window.tvKey && window.tvKey('$dir')", null)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 全屏视频中按返回 → 退出全屏
        if (customView != null) {
            webView.webChromeClient?.let { it.onHideCustomView() }
            return
        }
        // 先让页面处理：关闭查看器 / 返回上级目录
        webView.evaluateJavascript("(function(){try{return window.tvBack?window.tvBack():'no'}catch(e){return 'no'}})()") { result ->
            if (result == null || !result.contains("handled")) {
                // 页面未消费返回：非首页回到入口首页，首页则退出应用
                if (isHomePage()) finish() else loadHomePage()
            }
        }
    }

    /** 给页面用的轻量提示 */
    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        applyFullscreen()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(okLongRunnable)
        webView.stopLoading()
        webView.destroy()
        try { tts?.shutdown() } catch (e: Exception) { }
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            am.abandonAudioFocus(null)
        } catch (e: Exception) { }
        try { localServer.stop() } catch (e: Exception) { }
        super.onDestroy()
    }

    /**
     * 暴露给 WebView 的原生能力（注入为 window.TVNative）。
     * 远程页面用它发起后台缓存；离线页面用它重连、导入文件、读取本机信息。
     */
    private inner class Bridge {

        /**
         * 入口首页：进入「文件查看/播放」。
         * 已探测到服务器则打开远程文件页，否则打开本地离线文件页。
         */
        @JavascriptInterface
        fun openFiles() {
            runOnUiThread {
                val base = remoteBase
                if (base.isNotBlank()) {
                    loadServer(base)
                } else if (localBase.isNotBlank()) {
                    loadLocalPage()
                }
            }
        }

        /** 入口首页：进入英语益智小游戏（内置离线页面） */
        @JavascriptInterface
        fun openGame() {
            runOnUiThread {
                if (localBase.isBlank()) return@runOnUiThread
                pageReady = false
                webView.loadUrl("$localBase/game")
            }
        }

        /** 返回入口首页 */
        @JavascriptInterface
        fun goHome() {
            runOnUiThread { loadHomePage() }
        }

        /** 进入贪吃蛇小游戏 */
        @JavascriptInterface
        fun openSnake() {
            runOnUiThread {
                if (localBase.isBlank()) return@runOnUiThread
                pageReady = false
                webView.loadUrl("$localBase/snake")
            }
        }

        /** 朗读英文单词：系统 TTS 可用时返回 ok，否则返回 unavailable 由页面播放内置音频 */
        @JavascriptInterface
        fun speak(text: String?): String {
            if (text.isNullOrBlank()) return "unavailable"
            val engine = tts ?: return "unavailable"
            if (!ttsReady) return "unavailable"
            runOnUiThread {
                try {
                    engine.language = Locale.US
                    engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "word")
                } catch (e: Exception) {
                    Log.w(TAG, "tts speak failed: ${e.message}")
                }
            }
            return "ok"
        }

        /** 入口首页查询服务器连接状态 */
        @JavascriptInterface
        fun serverState(): String {
            return JSONObject().put("ok", remoteBase.isNotBlank()).put("base", remoteBase).toString()
        }

        /**
         * 后台缓存远程文件。返回 started/running/exists/no_space/skip/error。
         * 页面在播放视频/查看图片时调用，断网后即可从「远程缓存」离线播放。
         */
        @JavascriptInterface
        fun cacheRemote(url: String?, name: String?, size: Double): String {
            if (url.isNullOrBlank()) return "error"
            // 已在自动同步目录内：无需重复缓存
            if (syncManager.isSyncedPath(url)) return "skip"
            // 超大文件（>3GB）不自动缓存，避免拖垮电视存储与带宽
            if (size > MAX_AUTO_CACHE_BYTES) return "skip"
            return try {
                localServer.enqueueCache(url, name ?: "remote", size.toLong()).optString("state", "error")
            } catch (e: Exception) {
                "error"
            }
        }

        /** 页面主动请求重新探测服务器（重新连接按钮） */
        @JavascriptInterface
        fun retryRemote() {
            runOnUiThread { retryRemoteInternal() }
        }

        /** 切回本地离线页面 */
        @JavascriptInterface
        fun openLocal() {
            runOnUiThread { loadLocalPage() }
        }

        /** 从系统文件选择器导入文件到应用存储 */
        @JavascriptInterface
        fun importFiles() {
            runOnUiThread { pickFiles() }
        }

        /** 页面调用原生提示 */
        @JavascriptInterface
        fun toast(msg: String?) {
            runOnUiThread { toast(msg ?: "") }
        }

        /** 本地服务信息：上传地址、剩余空间等 */
        @JavascriptInterface
        fun localInfo(): String = localServer.infoJson().toString()
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val PREFS = "media_tv_prefs"
        private const val KEY_URL = "server_url"
        private const val KEY_URLS = "server_urls"
        private const val KEY_TOKEN = "server_token"
        private const val KEY_PWD = "server_pwd"
        // 局域网地址（家里同网络时优先使用，速度最快）
        private const val LAN_URL = "http://192.168.3.20:8000"
        // Tailscale 固定地址（PC 换到任意网络后仍可访问），登录 Tailscale 后填入
        private const val TAILSCALE_URL = "http://100.109.106.10:8000"
        // 首次启动预填的访问密码（避免电视遥控器逐字输入）
        private const val DEFAULT_PASSWORD = "m336699"
        // 地址探测超时（毫秒），过长会拖慢启动
        private const val PROBE_TIMEOUT_MS = 2000
        // 拉起 Tailscale 后等待用户开启连接的时间，然后自动重试探测
        private const val RETRY_DELAY_MS = 20000L
        // Tailscale 安卓客户端包名
        private const val TAILSCALE_PKG = "com.tailscale.ipn"
        // 长按确定键判定阈值（毫秒）
        private const val LONG_PRESS_MS = 700L
        // 自动缓存的文件大小上限（3GB）
        private const val MAX_AUTO_CACHE_BYTES = 3.0 * 1024 * 1024 * 1024
    }
}
