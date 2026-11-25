package com.player.tv

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 主 Activity：全屏 WebView 加载 TV 版 H5，适配电视遥控器操作。
 * - 首次启动弹出服务器地址配置
 * - 遥控器方向键/OK/返回键直通 WebView
 * - 菜单键重新配置服务器地址
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var customViewContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var prefs: SharedPreferences

    /** 主线程 Handler：用于确定键长按计时 */
    private val handler = Handler(Looper.getMainLooper())
    /** 长按确定键是否已触发，避免抬手时重复触发短按 */
    private var okLongFired = false
    /** 长按确定键到点后的动作：通知页面执行「设为默认文件夹」 */
    private val okLongRunnable = Runnable {
        okLongFired = true
        callTvKey("center-long")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 隐藏 ActionBar（双重保险，主题已 NoActionBar）
        supportActionBar?.hide()
        applyFullscreen()
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // 根布局：WebView + 全屏视频容器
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

        val url = prefs.getString(KEY_URL, null)
        if (url.isNullOrBlank()) {
            showServerConfigDialog(initial = true)
        } else {
            loadServer(url)
        }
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

            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                super.onReceivedError(view, errorCode, description, failingUrl)
                // 加载失败时提示用户重新配置
                if (errorCode == ERROR_HOST_LOOKUP || errorCode == ERROR_CONNECT || errorCode == ERROR_TIMEOUT) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "连接服务器失败：$description", Toast.LENGTH_LONG).show()
                    }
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

    /** 加载服务器地址的 TV 页面，自动拼接已保存的 token */
    private fun loadServer(baseUrl: String) {
        val clean = baseUrl.trim().trimEnd('/')
        val token = prefs.getString(KEY_TOKEN, "") ?: ""
        val sep = if (clean.contains("?")) "&" else "?"
        val url = if (clean.contains("/tv")) clean else "$clean/tv"
        val full = if (token.isNotBlank()) "$url${sep}token=$token" else url
        // 附加时间戳，避免电视 WebView 使用旧缓存页面
        val bust = if (full.contains("?")) "&_t=" else "?_t="
        webView.loadUrl("$full$bust${System.currentTimeMillis()}")
    }

    /** 用密码调用 /api/login 获取 token，成功后加载页面 */
    private fun loginAndLoad(baseUrl: String, password: String) {
        val clean = baseUrl.trim().trimEnd('/')
        Thread {
            try {
                val conn = java.net.URL("$clean/api/login").openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                conn.connectTimeout = 8000
                val body = """{"password":"$password"}"""
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                val text = if (code in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                }
                if (code == 200) {
                    val token = org.json.JSONObject(text).optString("token", "")
                    if (token.isNotBlank()) {
                        prefs.edit().putString(KEY_URL, clean).putString(KEY_TOKEN, token).apply()
                        runOnUiThread { loadServer(clean) }
                    } else {
                        runOnUiThread {
                            Toast.makeText(this, "登录失败：返回无 token", Toast.LENGTH_LONG).show()
                            showServerConfigDialog(initial = false)
                        }
                    }
                } else {
                    runOnUiThread {
                        Toast.makeText(this, "密码错误或服务器拒绝（$code）", Toast.LENGTH_LONG).show()
                        showServerConfigDialog(initial = false)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "连接服务器失败：${e.message}", Toast.LENGTH_LONG).show()
                    showServerConfigDialog(initial = false)
                }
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
            text = "请输入媒体服务器地址和密码\n例如 http://192.168.1.100:8000"
            textSize = 14f
            setTextColor(Color.parseColor("#cfd5e1"))
            setPadding(0, 0, 0, 16)
        }
        val urlInput = EditText(ctx).apply {
            // 首次使用时预填当前电脑的局域网地址，避免电视遥控器逐字输入
            val saved = prefs.getString(KEY_URL, "") ?: ""
            setText(if (saved.isNotBlank()) saved else DEFAULT_SERVER_URL)
            hint = DEFAULT_SERVER_URL
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#5a6478"))
            setBackgroundColor(Color.parseColor("#1b212e"))
            setPadding(32, 24, 32, 24)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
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
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(tip)
        container.addView(urlInput)
        container.addView(pwdLabel)
        container.addView(pwdInput)

        val dialog = AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(if (initial) "配置服务器" else "重新配置服务器")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("确定") { _, _ ->
                val url = urlInput.text.toString().trim()
                val pwd = pwdInput.text.toString()
                if (url.isBlank()) {
                    Toast.makeText(ctx, "地址不能为空", Toast.LENGTH_SHORT).show()
                    showServerConfigDialog(initial)
                } else {
                    // 记住地址与密码，下次打开无需重复输入
                    prefs.edit().putString(KEY_PWD, pwd).apply()
                    loginAndLoad(url, pwd)
                }
            }
            .setNegativeButton("取消") { d, _ ->
                if (initial) finishAffinity() else d.dismiss()
            }
            .create()
        dialog.show()
    }

    /** 按键处理：遥控器方向键交给页面脚本处理，返回键优先页面回退；确定键区分短按/长按 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 菜单键 → 重新配置服务器
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
            showServerConfigDialog(initial = false)
            return true
        }
        // 页面已加载时，方向键与确定键统一由页面处理，避免与 WebView 原生焦点导航重复响应
        if (webView.url?.contains("/tv") == true) {
            // 确定键：短按=打开；按住超过 LONG_PRESS_MS=设为默认打开文件夹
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
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        }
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
        super.onDestroy()
    }

    companion object {
        private const val PREFS = "media_tv_prefs"
        private const val KEY_URL = "server_url"
        private const val KEY_TOKEN = "server_token"
        private const val KEY_PWD = "server_pwd"
        // 首次启动预填的服务器地址（电脑当前局域网地址）
        private const val DEFAULT_SERVER_URL = "http://192.168.3.20:8000"
        // 首次启动预填的访问密码（避免电视遥控器逐字输入）
        private const val DEFAULT_PASSWORD = "m336699"
        // 长按确定键判定阈值（毫秒）
        private const val LONG_PRESS_MS = 700L
    }
}
