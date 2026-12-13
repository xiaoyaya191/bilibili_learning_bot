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
                    is BootState.Idle -> setStatus("准备中…", null, true)
                    is BootState.Installing -> setStatus("首次启动：安装系统镜像", st.msg, true)
                    is BootState.Starting -> setStatus("启动本地服务", st.msg, true)
                    is BootState.Waiting -> setStatus("等待服务响应", st.msg, true)
                    is BootState.Running -> showPanel(st.port)
                    is BootState.Failed -> {
                        setStatus("启动失败", st.reason, false)
                        retry.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun setStatus(title: String, detail: String?, busy: Boolean) {
        if (webView != null) return
        statusText.text = title
        detailText.text = detail ?: ""
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        if (retry.visibility != View.GONE && busy) retry.visibility = View.GONE
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showPanel(port: Int) {
        if (webView != null) return
        // debug 包里打开 WebView 远程调试，方便排查前端问题：
        // chrome://inspect 即可看到 127.0.0.1:18083
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        val wv = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = false
                useWideViewPort = false
                // 面板是响应式布局，按设备宽度渲染即可，不要桌面级视口
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                textZoom = 100
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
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
            }
            webChromeClient = WebChromeClient()
            loadUrl("http://127.0.0.1:$port/")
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
        webView?.let { (it.parent as? FrameLayout)?.removeView(it); it.destroy() }
        webView = null
        super.onDestroy()
    }
}
