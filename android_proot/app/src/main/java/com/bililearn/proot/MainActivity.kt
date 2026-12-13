package com.bililearn.proot

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var root: FrameLayout
    private lateinit var splash: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var detailText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var retry: Button
    private var webView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        PyService.start(this)
        observe()
    }

    private fun buildUi() {
        root = FrameLayout(this)
        setContentView(root)

        splash = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 120, 48, 48)
            setBackgroundColor(0xFF101014.toInt())
        }
        statusText = TextView(this).apply {
            textSize = 20f
            setTextColor(0xFFEDEDF2.toInt())
            text = "BiliLearn 启动中"
        }
        detailText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF8A8A99.toInt())
            setPadding(0, 24, 0, 0)
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            setPadding(0, 32, 0, 0)
        }
        retry = Button(this).apply {
            text = "重试"
            visibility = View.GONE
            setOnClickListener {
                webView?.destroy(); webView = null
                root.removeAllViews(); root.addView(splash)
                PyService.stop(this@MainActivity)
                PyService.start(this@MainActivity)
            }
        }
        val modules = Button(this).apply {
            text = "可选模块（ASR / 语义检索）"
            setOnClickListener { showModuleDialog() }
        }
        val scroll = ScrollView(this).apply {
            addView(detailText)
        }
        splash.addView(statusText)
        splash.addView(progress)
        splash.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        splash.addView(retry)
        splash.addView(modules)
        root.addView(splash)
    }

    /**
     * 可选模块安装。选择后停服务 → proot 里跑 pip → 装完重启服务。
     * 输出直接回显在弹窗的滚动区里，方便看进度和报错。
     */
    private fun showModuleDialog() {
        val items = ModuleInstaller.PRESETS.map { m ->
            val installed = ModuleInstaller.isInstalled(this, m)
            "${m.title}${if (installed) "（已装）" else ""}\n${m.desc}"
        }.toTypedArray()

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("安装可选模块")
            .setItems(items) { _, idx -> installModule(ModuleInstaller.PRESETS[idx]) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun installModule(m: ModuleInstaller.Module) {
        val log = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFCCCCD4.toInt())
            setPadding(32, 24, 32, 24)
            text = "准备安装 ${m.title}…\n"
        }
        val scroll = ScrollView(this).apply { addView(log) }
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("安装 ${m.title}")
            .setView(scroll)
            .setNegativeButton("后台运行", null)
            .setPositiveButton("关闭", null)
            .create()
        dlg.show()

        // 装模块要写 rootfs，必须先停掉 python 服务
        PyService.stop(this)

        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val ctx = this@MainActivity
            val cmd = ModuleInstaller.buildCommand(ctx, m)
            val env = Proot.buildEnv(ctx, File(ctx.filesDir, "app"))
            val pb = ProcessBuilder(cmd)
            pb.environment().clear()
            pb.environment().putAll(env)
            pb.redirectErrorStream(true)

            val p = runCatching { pb.start() }.getOrElse { e ->
                runOnUiThread { log.append("\n启动失败: ${e.message}\n") }
                return@launch
            }
            p.inputStream.bufferedReader().forEachLine { line ->
                runOnUiThread {
                    log.append(line + "\n")
                    scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
            val code = p.waitFor()
            runOnUiThread {
                log.append(if (code == 0) "\n安装完成 ✓\n重启服务中…" else "\n安装失败（code=$code）\n")
            }
            if (code == 0) {
                PyService.start(ctx)
                runOnUiThread { recreate() }
            }
        }
    }

    private fun observe() {
        lifecycleScope.launch {
            PyService.state.collect { st ->
                when (st) {
                    is BootState.Idle -> setStatus("准备中…", null, true, -1)
                    is BootState.Installing ->
                        setStatus("首次启动：安装系统镜像", st.msg, true, st.pct)
                    is BootState.Starting -> setStatus("启动本地服务", st.msg, true, -1)
                    is BootState.Waiting -> setStatus("等待服务响应", st.msg, true, -1)
                    is BootState.Running -> showPanel(st.port)
                    is BootState.Failed -> {
                        setStatus("启动失败", st.reason, false, -1)
                        retry.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun setStatus(title: String, detail: String?, busy: Boolean, pct: Int = -1) {
        if (webView != null) return
        statusText.text = title
        detailText.text = detail ?: ""
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        // 有确定百分比就切成 determinate，用户能看出还要等多久
        if (pct >= 0) {
            progress.isIndeterminate = false
            progress.max = 100
            progress.progress = pct
        } else {
            progress.isIndeterminate = true
        }
        if (retry.visibility != View.GONE && busy) retry.visibility = View.GONE
    }

    /**
     * WebView 太老时的替代路径：把面板交给系统浏览器打开。
     *
     * 为什么这样能行：Flask 只绑 127.0.0.1，同设备的任何浏览器访问
     * http://localhost:<port> 都是通的，而且 cookie 归那个浏览器自己管，
     * 不再受这版老 WebView 的缺陷影响。
     */
    private fun showBrowserFallback(port: Int, info: WebViewProbe.Info) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 120, 48, 48)
            setBackgroundColor(0xFF101014.toInt())
        }
        val title = TextView(this).apply {
            textSize = 20f
            setTextColor(0xFFEDEDF2.toInt())
            text = "系统 WebView 版本过低"
        }
        val detail = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFF9A9AA8.toInt())
            setPadding(0, 24, 0, 0)
            text = buildString {
                append("当前：")
                append(info.packageName ?: "未知")
                append(" ")
                append(info.versionName ?: "未知")
                append("\n需要 ≥ ${WebViewProbe.MIN_MAJOR}\n\n")
                append("这版内核存不住登录态，面板会卡在免责声明反复确认。")
                append("可以改用其他浏览器打开本机面板：")
            }
        }
        val url = "http://localhost:$port/"

        val open = Button(this).apply {
            text = "用默认浏览器打开面板"
            setOnClickListener {
                runCatching {
                    startActivity(android.content.Intent(
                        android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                }
            }
        }
        val firefox = Button(this).apply {
            text = "下载 Firefox"
            setOnClickListener {
                runCatching {
                    startActivity(android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://www.mozilla.org/firefox/browsers/mobile/android/")))
                }
            }
        }
        val hint = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF9A9AA8.toInt())
            setPadding(0, 32, 0, 0)
            text = "面板地址：$url\n装好浏览器后，把地址粘进去即可。"
        }

        box.addView(title)
        box.addView(detail)
        box.addView(open)
        box.addView(firefox)
        box.addView(hint)
        root.removeAllViews()
        root.addView(box)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showPanel(port: Int) {
        if (webView != null) return

        // 老 WebView 的 cookie 存不住，进去就是免责声明死循环，不如在这拦下
        val wvInfo = WebViewProbe.detect(this)
        android.util.Log.i("BiliLearnProot",
            "webview: ${wvInfo.packageName} v${wvInfo.versionName} usable=${wvInfo.usable}")
        if (!wvInfo.usable) {
            showBrowserFallback(port, wvInfo)
            return
        }

        // debug 包里打开 WebView 远程调试，方便排查前端问题：
        // chrome://inspect 即可看到 127.0.0.1:18083
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        // 必须在创建 WebView 之前打开 cookie 接受开关。
        // 老版本 WebView 在 WebView 构造之后再改 CookieManager 的全局开关
        // 不一定会作用于已存在的实例，表现就是 Set-Cookie 被丢弃、session 丢。
        android.webkit.CookieManager.getInstance().apply {
            setAcceptCookie(true)
            if (BuildConfig.DEBUG) {
                android.util.Log.i("BiliLearnProot", "cookie accept=${acceptCookie()}")
            }
        }

        val wv = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                // 存储三件套：面板用它记主题/语言，Flask session 靠 cookie
                domStorageEnabled = true            // localStorage / sessionStorage
                databaseEnabled = true              // WebSQL（老内核会用到）
                cacheMode = WebSettings.LOAD_DEFAULT

                loadWithOverviewMode = false
                useWideViewPort = false
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                textZoom = 100
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            setBackgroundColor(0xFF101014.toInt())
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView?, request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    // 只处理主文档错误，子资源失败不打扰用户
                    if (request?.isForMainFrame == true) {
                        detailText.text = "页面加载失败：${error?.description ?: ""}\n下拉或点重试"
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // cookie 默认只驻留内存，进程被强杀（force-stop / 系统回收）就丢，
                    // 表现为「确认过免责声明，下次启动又让你确认」。每次页面加载完
                    // 落一次盘，最坏情况也只丢最后一次操作。
                    runCatching { android.webkit.CookieManager.getInstance().flush() }
                }
            }
            webChromeClient = WebChromeClient()
            // 用 localhost 而不是 127.0.0.1：Chrome 把 localhost 当 secure context，
            // cookie 的 SameSite 处理更正常。实测老 WebView 走 IP 会丢 session cookie，
            // 导致「点完免责声明确认又跳回去」。
            loadUrl("http://localhost:$port/")
        }

        // 面板靠 Flask session cookie 维持「已读免责声明 / 已登录」状态。
        // WebView 默认未必接受 cookie，且老版本对 localhost 判定保守，
        // 不显式打开就会出现「点完确认又跳回免责声明」。
        android.webkit.CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
            if (BuildConfig.DEBUG) {
                android.util.Log.i("BiliLearnProot",
                    "cookie: accept=${acceptCookie()} url=http://localhost:$port/")
            }
        }
        webView = wv
        root.removeAllViews()
        root.addView(wv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override fun onBackPressed() {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        // cookie 默认只在内存里，进程被杀就丢。必须先 flush 再销毁 WebView，
        // 否则「确认过免责声明」的状态下次启动就没了。
        runCatching { android.webkit.CookieManager.getInstance().flush() }
        webView?.let { (it.parent as? FrameLayout)?.removeView(it); it.destroy() }
        webView = null
        super.onDestroy()
    }
}
