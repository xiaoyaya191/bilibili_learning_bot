package com.bililearn.proot

import android.content.Context
import android.util.Log
import java.io.File
import java.util.zip.ZipInputStream

/**
 * proot 环境安装与进程启动。
 *
 * Android 10+ 的 W^X 限制：app 私有数据目录里的文件不能被 execve()。
 * 所以只有两个东西可以执行 —— 必须来自 nativeLibraryDir 的系统解压目录：
 *   1. libproot.so        proot 主程序
 *   2. libproot_loader.so proot 的 loader
 * rootfs 里的 python 二进制不需要可执行位：loader 是 mmap + 跳转，
 * 不走 execve，只需要读权限。
 */
object Proot {

    private const val TAG = "BiliLearnProot"

    /** 与 python 侧 utils/web_launcher.py 的 DEFAULT_WEB_PORT 保持一致。 */
    const val WEB_PORT = 18083

    private const val ROOTFS = "rootfs"
    private const val STAMP = ".installed"
    /** 源码版本戳。升级 APK 后靠它判断要不要重解源码（rootfs 不动）。 */
    private const val SRC_STAMP = ".src-version"
    private const val DATA = "data"
    private const val TMP = "proot-tmp"

    fun nativeLibDir(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir)
    fun rootfs(ctx: Context) = File(ctx.filesDir, ROOTFS)
    fun dataDir(ctx: Context) = File(ctx.filesDir, DATA).apply { mkdirs() }
    private fun tmpDir(ctx: Context) = File(ctx.filesDir, TMP).apply { mkdirs() }

    /** python 源码解到 rootfs 内的 /opt/bililearn，用 proot 的相对路径访问。 */
    private const val APP_IN_ROOTFS = "/opt/bililearn"

    fun abiTag(): String =
        if (android.os.Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")) "arm64" else "amd64"

    /**
     * rootfs 由 Gradle flavor（arm64 / x64）各带一份，文件名统一为 rootfs.bin。
     * 运行时不用关心设备架构，flavor 已经替你选好了。
     */
    private const val ROOTFS_ASSET = "rootfs.bin"

    fun isInstalled(ctx: Context): Boolean =
        File(rootfs(ctx), STAMP).exists() &&
                (File(rootfs(ctx), "usr/bin/python3").exists() ||
                        File(rootfs(ctx), "usr/bin/python3.11").exists())

    /**
     * 首次启动解压 rootfs。纯文件 IO，不涉及 exec，数据目录完全可以用。
     *
     * @param onProgress (描述文字, 百分比 0..100 或 -1 表示不定进度)
     */
    fun installIfNeeded(ctx: Context, onProgress: (String, Int) -> Unit) {
        if (isInstalled(ctx)) {
            // rootfs 已经在，但 APK 升级后源码可能是新的，单独处理
            syncSourceIfNeeded(ctx, onProgress)
            return
        }
        val target = rootfs(ctx)
        onProgress("清理旧环境…", -1)
        target.deleteRecursively()
        target.mkdirs()

        // 用压缩包总字节做分母。gzip 是流式的，读了多少字节基本等于解了多少。
        val totalBytes = runCatching {
            ctx.assets.openFd(ROOTFS_ASSET).use { it.length }
        }.getOrDefault(0L)

        onProgress("解压系统镜像…", 0)
        var lastPct = -1
        var lastBytes = 0L

        ctx.assets.open(ROOTFS_ASSET, android.content.res.AssetManager.ACCESS_STREAMING).use { raw ->
            val counting = object : java.io.InputStream() {
                var read = 0L
                override fun read(): Int = raw.read().also { if (it >= 0) read++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    raw.read(b, off, len).also { if (it > 0) read += it }
                override fun close() = raw.close()
            }
            java.util.zip.GZIPInputStream(counting.buffered(128 * 1024), 128 * 1024).use { gz ->
                TarExtractor.extract(gz, target) { _, entries ->
                    // 压缩流的读取进度就是这个 counting 流的读取量
                    val done = counting.read
                    if (totalBytes > 0) {
                        val pct = ((done * 100) / totalBytes).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            lastBytes = done
                            onProgress("解压系统镜像 $pct%（$entries 个文件）", pct)
                        }
                    } else if (entries % 200 == 0) {
                        onProgress("解压中… $entries 个文件", -1)
                    }
                }
            }
        }
        File(target, STAMP).writeText(System.currentTimeMillis().toString())
        onProgress("系统镜像就绪", 100)

        // 源码放进 rootfs 里，避免 proot bind 外部目录带来的路径歧义
        extractSource(ctx, onProgress)
        onProgress("全部就绪", -1)
    }

    /** 把 assets 里的 Python 源码解到 rootfs/opt/bililearn，并写下版本戳。 */
    private fun extractSource(ctx: Context, onProgress: (String, Int) -> Unit) {
        val appDir = File(rootfs(ctx), APP_IN_ROOTFS.trimStart('/'))
        onProgress("解压应用代码…", -1)
        // 先清空旧代码，避免升级后遗留已删除的模块
        appDir.deleteRecursively()
        appDir.mkdirs()
        ctx.assets.open("bililearn-src.bin", android.content.res.AssetManager.ACCESS_STREAMING).use { raw ->
            java.util.zip.GZIPInputStream(raw.buffered(128 * 1024), 128 * 1024).use { gz ->
                TarExtractor.extract(gz, appDir) { _, n ->
                    if (n % 100 == 0) onProgress("解压应用代码… $n", -1)
                }
            }
        }
        File(rootfs(ctx), SRC_STAMP).writeText(sourceVersion(ctx))
    }

    /**
     * 这个 APK 里带的源码版本，来自构建时算的源码包摘要（BuildConfig.SRC_VERSION）。
     */
    private fun sourceVersion(ctx: Context): String = BuildConfig.SRC_VERSION

    /**
     * APK 升级后，rootfs 不必重装，但源码要跟着换。
     * 只改 Python 代码的更新，走的就是这条路径：几秒钟，不动 300MB 的镜像。
     */
    private fun syncSourceIfNeeded(ctx: Context, onProgress: (String, Int) -> Unit) {
        val stamp = File(rootfs(ctx), SRC_STAMP)
        if (stamp.exists() && runCatching { stamp.readText() }.getOrNull() == sourceVersion(ctx)) {
            return
        }
        extractSource(ctx, onProgress)
        onProgress("应用代码已更新", -1)
    }

    /**
     * 组装 proot 命令行。
     *
     * 关键点：
     *  - PROOT_LOADER 指向 nativeLibraryDir 里的 loaders，绕开 W^X
     *  - PROOT_TMP_DIR 必须在可写目录
     *  - -b 把 rootfs 内的 HOME 映射到 app 数据目录，卸载前可备份
     */
    fun buildCommand(ctx: Context, appDir: File): List<String> {
        val lib = nativeLibDir(ctx)
        val rfs = rootfs(ctx)
        val data = dataDir(ctx)

        return listOf(
            File(lib, "libproot.so").absolutePath,
            "-r", rfs.absolutePath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${data.absolutePath}:/root",
            "-w", APP_IN_ROOTFS,
            "/usr/bin/python3", "web_panel.py"
        )
    }

    fun buildEnv(ctx: Context, appDir: File): Map<String, String> {
        val lib = nativeLibDir(ctx)
        val tmp = tmpDir(ctx)
        return mapOf(
            "PROOT_LOADER" to File(lib, "libproot_loader.so").absolutePath,
            "PROOT_TMP_DIR" to tmp.absolutePath,
            "PROOT_NO_SECCOMP" to "1",
            "LD_LIBRARY_PATH" to lib.absolutePath,
            "HOME" to "/root",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "LANG" to "C.UTF-8",
            "PYTHONUNBUFFERED" to "1",
            "PYTHONDONTWRITEBYTECODE" to "1",
            // 手机端不需要托盘，也不要自动开浏览器
            "BILI_TRAY_DISABLED" to "1",
            "BILI_WEB_AUTO_OPEN" to "0",
            // 用户数据显式落到 /root（已 bind 到 app 私有目录），
            // 这样配置/知识库都在可备份的位置，而不是 rootfs 里
            "BILI_USER_DATA_DIR" to "/root/.bililearn",
            "WEB_HOST" to "127.0.0.1",
            "WEB_PORT" to WEB_PORT.toString(),
            "TMPDIR" to "/tmp"
        )
    }
}
