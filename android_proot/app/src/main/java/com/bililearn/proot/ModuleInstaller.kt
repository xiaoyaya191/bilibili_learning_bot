package com.bililearn.proot

import android.content.Context
import java.io.File

/**
 * 可选模块安装器。
 *
 * 设计取舍：ASR / 语义检索这些可选依赖体积很大（torch 光 arm64 就 200MB+），
 * 塞进基线 APK 不划算。但它们在 glibc aarch64 上**都有现成 wheel**，
 * 所以在 rootfs 里直接 pip install 就行，用户不需要编译任何东西。
 *
 * 安装过程会写 rootfs 的 site-packages，因此必须先停掉正在跑的 python，
 * 装完再重启服务。
 */
object ModuleInstaller {

    /** 预设模块。command 是跑在 proot 里的 pip 参数。 */
    data class Module(
        val id: String,
        val title: String,
        val desc: String,
        val packages: List<String>,
    )

    val PRESETS = listOf(
        Module(
            id = "semantic",
            title = "语义检索",
            desc = "sentence-transformers，约 500MB。让知识库按意思搜索而不是关键词。",
            packages = listOf("sentence-transformers>=5.1,<6"),
        ),
        Module(
            id = "asr",
            title = "语音识别（ASR）",
            desc = "funasr + torch，约 1.5GB。本地转写音频/视频，CPU 推理会比较慢。",
            packages = listOf("funasr", "torch", "torchaudio"),
        ),
    )

    fun isInstalled(ctx: Context, m: Module): Boolean {
        val dist = File(Proot.rootfs(ctx),
            "usr/local/lib/python3.11/dist-packages")
        return m.packages.all { pkg ->
            val name = pkg.substringBefore(">").substringBefore("<").substringBefore("=")
                .replace('-', '_')
            // 只做粗判：目录存在即认为装过
            File(dist, name).exists() ||
                    File(dist, name.replace("_", "-")).exists() ||
                    dist.listFiles()?.any {
                        it.name.lowercase().startsWith(name.lowercase())
                    } == true
        }
    }

    /**
     * 生成装模块用的 proot 命令。
     * pip 本身也在 rootfs 里，走的是同一个 proot 环境，所以 wheel 的 glibc 匹配自动成立。
     */
    fun buildCommand(ctx: Context, m: Module): List<String> {
        val lib = Proot.nativeLibDir(ctx)
        val rfs = Proot.rootfs(ctx)
        val data = Proot.dataDir(ctx)
        return listOf(
            File(lib, "libproot.so").absolutePath,
            "-r", rfs.absolutePath,
            "-b", "/proc", "-b", "/sys",
            "-b", "${data.absolutePath}:/root",
            "/usr/bin/python3", "-m", "pip", "install",
            "--no-cache-dir", "--break-system-packages",
        ) + m.packages
    }
}
