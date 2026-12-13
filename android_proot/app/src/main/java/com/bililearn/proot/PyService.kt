package com.bililearn.proot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 持有 python 子进程的前台服务。
 * 进程被 proot 托管，退出时连带清理。
 */
class PyService : Service() {

    companion object {
        private const val TAG = "BiliLearnProot"
        private const val CHANNEL = "bililearn_run"
        private const val NOTIF_ID = 1001

        /**
         * 单例 flow：Activity 可能在 Service 创建之前就订阅了，
         * 如果用 @Volatile var + 后期赋值，会订阅到一个之后被替换掉的对象。
         */
        val state: MutableStateFlow<BootState> = MutableStateFlow(BootState.Idle)

        fun start(ctx: Context) {
            val i = Intent(ctx, PyService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, PyService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    private var logFile: File? = null

    /** 直接写 companion 的同一个 flow，不再另起一个。 */
    private fun setState(s: BootState) { state.value = s }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification("准备中…"))
        if (process == null) scope.launch { boot() }
        return START_STICKY
    }

    private fun boot() {
        try {
            state.value = BootState.Installing("检查系统镜像", -1)
            Proot.installIfNeeded(this) { msg, pct ->
                state.value = BootState.Installing(msg, pct)
            }

            state.value = BootState.Starting("启动本地服务…")
            // 先用手机当前网络的 DNS 覆盖 rootfs 里的，否则 B 站接口全解析失败
            DnsSync.apply(this)
            startProcess()

            state.value = BootState.Waiting("等待服务响应…")
            val ok = waitHealthy(120_000)
            state.value = if (ok) {
                notifyText("本地服务运行中")
                BootState.Running(Proot.WEB_PORT)
            } else {
                BootState.Failed("服务启动超时，${logFile?.absolutePath ?: ""} 查看日志")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "boot failed", t)
            state.value = BootState.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun startProcess() {
        val ctx = this
        val cmd = Proot.buildCommand(ctx, File(ctx.filesDir, "app"))
        val env = Proot.buildEnv(ctx, File(ctx.filesDir, "app"))
        Log.i(TAG, "exec: ${cmd.joinToString(" ")}")

        val log = File(ctx.filesDir, "boot.log")
        logFile = log
        log.writeText("")
        val pb = ProcessBuilder(cmd)
        pb.environment().clear()
        pb.environment().putAll(env)
        pb.directory(File(Proot.rootfs(ctx), "home/bililearn").apply { mkdirs() })
        pb.redirectErrorStream(true)

        val p = pb.start()
        process = p
        // 收集输出到日志，同时打到 logcat
        scope.launch {
            runCatching {
                log.outputStream().bufferedWriter().use { w ->
                    p.inputStream.bufferedReader().forEachLine { line ->
                        w.appendLine(line); w.flush()
                        Log.d(TAG, "py: $line")
                    }
                }
            }
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            Log.w(TAG, "python exited with $code")
            if (state.value !is BootState.Failed) {
                state.value = BootState.Failed("进程退出（code=$code）")
            }
            stopSelf()
        }
    }

    /**
     * Android 7 (API 25) 的 java.lang.Process 没有 isAlive()（Java 8 API），
     * 用 exitValue() 抛 IllegalThreadStateException 判断更兼容。
     */
    private fun Process.isRunningCompat(): Boolean = try {
        exitValue()
        false
    } catch (e: IllegalThreadStateException) {
        true
    }

    private fun waitHealthy(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (checkHealth()) return true
            if (process?.isRunningCompat() == false) return false
            Thread.sleep(500)
        }
        return false
    }

    private fun checkHealth(): Boolean = runCatching {
        val c = URL("http://127.0.0.1:${Proot.WEB_PORT}/api/health").openConnection() as HttpURLConnection
        c.connectTimeout = 800
        c.readTimeout = 800
        val ok = c.responseCode in 200..299
        c.disconnect()
        ok
    }.getOrDefault(false)

    override fun onDestroy() {
        process?.let {
            it.destroy()
            if (!it.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) it.destroyForcibly()
        }
        process = null
        scope.launch { }.let { }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- 通知 ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) != null) return
        val ch = NotificationChannel(CHANNEL, getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)

        return builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun notifyText(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, notification(text))
    }
}

sealed interface BootState {
    data object Idle : BootState
    /** pct = 0..100，-1 表示不定进度 */
    data class Installing(val msg: String, val pct: Int = -1) : BootState
    data class Starting(val msg: String) : BootState
    data class Waiting(val msg: String) : BootState
    data class Running(val port: Int) : BootState
    data class Failed(val reason: String) : BootState
}
