package li.lyc.lzuapp.ui.ykt

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.runBlocking
import li.lyc.lzuapp.BuildConfig
import li.lyc.lzuapp.KcbApplication
import li.lyc.lzuapp.R
import li.lyc.lzuapp.theme.ThemeColor
import li.lyc.lzuapp.theme.ThemeMode
import li.lyc.lzuapp.theme.colorSchemeFor
import li.lyc.lzuapp.theme.resolveDarkTheme

/** 纯 View WebView 容器页（宿舍电费/收银台）的配色快照，与 App 主题配色/深浅模式保持一致。 */
internal data class WebChromePalette(
    val dark: Boolean,
    val background: Int,
    val onBackground: Int,
    val onSurfaceVariant: Int,
)

internal data class WebChromeViews(
    val root: FrameLayout,
    val webContainer: FrameLayout,
)

/** 从 AuthStore 读取当前主题设置并解析为 ARGB 配色，保证独立 Activity 与 Compose 主题观感统一。 */
internal fun ComponentActivity.resolveWebChromePalette(): WebChromePalette {
    val authState = runCatching {
        runBlocking {
            (application as KcbApplication).container.authStore.current()
        }
    }.getOrNull()
    val mode = ThemeMode.fromStorage(authState?.themeMode)
    val color = ThemeColor.fromStorage(authState?.themeColor)
    val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    val dark = resolveDarkTheme(mode, systemDark)
    val scheme = colorSchemeFor(color, dark)
    return WebChromePalette(
        dark = dark,
        background = scheme.background.toArgb(),
        onBackground = scheme.onBackground.toArgb(),
        onSurfaceVariant = scheme.onSurfaceVariant.toArgb(),
    )
}

internal fun Context.dpToPx(dp: Int): Int = TypedValue.applyDimension(
    TypedValue.COMPLEX_UNIT_DIP,
    dp.toFloat(),
    resources.displayMetrics,
).toInt()

/**
 * 构建并挂载纯 View WebView Activity 的通用外壳（顶栏返回 + 标题 + WebView 容器 + 业务覆盖层）。
 * 必须先调用 [ComponentActivity.setContentView] 安装 DecorView 后再配置 WindowInsetsController，
 * 否则在 Android 15 (API 35+) 上 window.insetsController 为 null 会触发 NullPointerException。
 */
internal fun ComponentActivity.installWebChromeContent(
    titleText: String,
    palette: WebChromePalette,
    addOverlays: (root: FrameLayout) -> Unit = {},
): WebChromeViews {
    val root = FrameLayout(this).apply { setBackgroundColor(palette.background) }
    val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    val topBar = FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpToPx(56))
        setBackgroundColor(palette.background)
    }
    val backBtn = ImageButton(this).apply {
        setImageResource(R.drawable.ic_arrow_back_24)
        setColorFilter(palette.onBackground)
        contentDescription = "返回"
        background = null
        layoutParams = FrameLayout.LayoutParams(
            dpToPx(48), dpToPx(48), Gravity.START or Gravity.CENTER_VERTICAL,
        )
        setOnClickListener { onBackPressedDispatcher.onBackPressed() }
    }
    val title = TextView(this).apply {
        text = titleText
        textSize = 20f
        setTextColor(palette.onBackground)
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_VERTICAL,
        ).apply { marginStart = dpToPx(56) }
    }
    topBar.addView(backBtn)
    topBar.addView(title)
    column.addView(topBar)

    val webContainer = FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    column.addView(webContainer)
    root.addView(column)
    addOverlays(root)

    setContentView(root)

    WindowCompat.setDecorFitsSystemWindows(window, false)
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = !palette.dark
        isAppearanceLightNavigationBars = !palette.dark
    }
    ViewCompat.setOnApplyWindowInsetsListener(topBar) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
        v.setPadding(0, bars.top, 0, 0)
        v.layoutParams = v.layoutParams.apply { height = dpToPx(56) + bars.top }
        insets
    }
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
        v.setPadding(0, 0, 0, bars.bottom)
        insets
    }
    ViewCompat.requestApplyInsets(root)
    return WebChromeViews(root = root, webContainer = webContainer)
}

/** 安全销毁 WebView 并从父容器移除。 */
internal fun destroyWebViewSafely(webView: WebView?) {
    webView ?: return
    (webView.parent as? ViewGroup)?.removeView(webView)
    webView.stopLoading()
    webView.loadUrl("about:blank")
    webView.destroy()
}

private val BLOCKED_EXTERNAL_SCHEMES = setOf("file", "content", "javascript", "data", "about", "blob")
private val PAYMENT_SCHEMES = setOf("weixin", "alipays")

/**
 * 从 WebView 安全唤起外部协议（支付 App、拨号等）：
 * 拦截高危本地/脚本协议，为 ACTION_VIEW 附加 CATEGORY_BROWSABLE 防止唤起非公开内部组件；
 * 微信/支付宝协议在部分 ROM/双开环境下若 BROWSABLE 无法解析，回退标准 ACTION_VIEW。
 */
internal fun Context.openExternalUriSafely(uri: Uri): Boolean {
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme in BLOCKED_EXTERNAL_SCHEMES) return false
    if (scheme == "tel") {
        return runCatching { startActivity(Intent(Intent.ACTION_DIAL, uri)) }.isSuccess
    }
    val browsable = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    if (runCatching { startActivity(browsable) }.isSuccess) return true
    if (scheme in PAYMENT_SCHEMES) {
        return runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }.isSuccess
    }
    return false
}

/** 日志脱敏：仅保留 scheme://host[:port]/path，剥离 query、fragment 及 userinfo 中的敏感参数。 */
internal fun redactUrlForLog(url: String?): String {
    if (url.isNullOrBlank()) return ""
    return runCatching {
        val u = java.net.URI(url)
        buildString {
            u.scheme?.let { append(it).append("://") }
            u.host?.let { append(it) }
            if (u.port > 0) append(':').append(u.port)
            u.rawPath?.let { append(it) }
        }.ifEmpty { url.substringBefore('?').substringBefore('#') }
    }.getOrElse { url.substringBefore('?').substringBefore('#') }
}

internal fun webDebugLog(tag: String, msg: String) {
    if (BuildConfig.DEBUG) Log.d(tag, msg)
}
