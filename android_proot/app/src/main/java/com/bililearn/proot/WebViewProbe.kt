package com.bililearn.proot

import android.content.Context
import android.os.Build
import android.webkit.WebView

/**
 * 探测系统 WebView 的版本。
 *
 * 面板前端依赖现代 JS（最早一批用了可选链，构建时已经降到 ES5），
 * 但更要命的是老 WebView 的 cookie 行为：实测 Chrome 55 上
 * Flask 的 session cookie 存不住，会导致「点完免责声明确认又跳回去」的死循环，
 * 而且这个问题在应用层没法修（Set-Cookie 直接被内核丢弃）。
 *
 * 所以低于 [MIN_MAJOR] 的 WebView 就直接引导用户换浏览器打开面板。
 */
object WebViewProbe {

    /** 低于这个主版本号认为不可用。Chrome 80 是可选链落地版本，也顺手当分界线。 */
    const val MIN_MAJOR = 80

    data class Info(
        val packageName: String?,
        val versionName: String?,
        val major: Int,
        val usable: Boolean,
    )

    fun detect(ctx: Context): Info {
        val pkg = currentProviderPackage(ctx)
        val versionName = pkg?.let {
            runCatching {
                ctx.packageManager.getPackageInfo(it, 0).versionName
            }.getOrNull()
        }
        val major = versionName?.substringBefore('.')?.toIntOrNull() ?: 0
        return Info(
            packageName = pkg,
            versionName = versionName,
            major = major,
            usable = major >= MIN_MAJOR,
        )
    }

    @Suppress("DEPRECATION")
    private fun currentProviderPackage(ctx: Context): String? {
        // API 26+ 有官方接口，直接问内核当前生效的是哪个 WebView 实现
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { WebView.getCurrentWebViewPackage() }
                .getOrNull()?.let { return it.packageName }
        }
        // 兜底：直接按包名查
        return runCatching {
            ctx.packageManager.getPackageInfo("com.google.android.webview", 0).packageName
        }.getOrNull() ?: runCatching {
            ctx.packageManager.getPackageInfo("com.android.webview", 0).packageName
        }.getOrNull()
    }
}
