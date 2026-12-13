package li.lyc.lzuapp.ui.ykt

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import li.lyc.lzuapp.BuildConfig
import li.lyc.lzuapp.KcbApplication
import li.lyc.lzuapp.data.repo.YktRepository
import li.lyc.lzuapp.util.viewModelFactory
import java.io.ByteArrayInputStream

private const val TAG = "ElecWV"

/**
 * 白屏修复注入：部分设备 WebView 对 `translateZ(0)`/`matrix3d` 这类强制 GPU 合成层的
 * transform 渲染异常，导致校付宝 H5 的 iScroll 滚动容器只剩背景。注入 MutationObserver
 * 剥除内联样式里的 translateZ（matrix3d 退化为等价 2D matrix）。
 */
internal val ANTI_GPU_LAYER_JS = """
    (function(){
      if (window.__lzuNoZ) return; window.__lzuNoZ = true;
      var strip = function(el){
        try {
          if (!el || !el.style || !el.style.transform) return;
          var t = el.style.transform;
          if (t.indexOf('translateZ') < 0 && t.indexOf('matrix3d') < 0) return;
          var nt = t.replace(/,?\s*translateZ\([^)]*\)/g, '');
          if (nt.indexOf('matrix3d') >= 0) {
            nt = nt.replace(/matrix3d\(([^)]*)\)/g, function(m, g){
              var p = g.split(',');
              if (p.length !== 16) return 'none';
              return 'matrix(' + [p[0], p[1], p[4], p[5], p[12], p[13]].join(',') + ')';
            });
          }
          el.style.transform = nt;
        } catch (e) {}
      };
      try {
        new MutationObserver(function(ms){
          for (var i = 0; i < ms.length; i++) strip(ms[i].target);
        }).observe(document.documentElement, {attributes: true, attributeFilter: ['style'], subtree: true});
      } catch (e) {}
      var all = document.querySelectorAll('[style]');
      for (var i = 0; i < all.length; i++) strip(all[i]);
    })();
""".trimIndent()

data class ElecUiState(
    /** 正在静默校验登录态 + 签 ST */
    val loading: Boolean = true,
    /** 入口准备失败（致命，整页错误 + 重试） */
    val error: String? = null,
    /** 校付宝入口 URL（含一次性 ST） */
    val url: String? = null,
    /** WebView 主框架加载失败（页内错误覆盖层，可重试：重新签 ST 加载） */
    val pageError: String? = null,
)

class ElecViewModel(private val repo: YktRepository) : ViewModel() {

    private val _uiState = MutableStateFlow(ElecUiState())
    val uiState: StateFlow<ElecUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    /**
     * 进入页面：已签好 URL 则不重签（ST 一次性，且校付宝会话靠 WebView Cookie 维持，
     * 二次进页原 URL 仍可用）；否则静默校验登录态并签 ST 组入口 URL。
     */
    fun enter() {
        val s = _uiState.value
        if (s.url != null) {
            _uiState.value = s.copy(loading = false, error = null, pageError = null)
            return
        }
        if (loadJob?.isActive == true) return
        loadJob = viewModelScope.launch {
            _uiState.value = ElecUiState(loading = true)
            when (val r = repo.elecPortalUrl()) {
                is YktRepository.YktResult.Ok ->
                    _uiState.value = ElecUiState(loading = false, url = r.data)
                is YktRepository.YktResult.Err ->
                    _uiState.value = ElecUiState(loading = false, error = r.message)
            }
        }
    }

    /** 页面加载失败重试：清掉旧 URL 重新签 ST（旧 ST 可能已被消费） */
    fun retry() {
        _uiState.value = ElecUiState(loading = true)
        enter()
    }

    fun onPageError(msg: String) {
        _uiState.value = _uiState.value.copy(pageError = msg)
    }
}

/**
 * 宿舍电费页：内嵌校付宝官方 H5（与官方 App 同一入口、同一会话机制）。
 * 采用独立纯 View Activity 以规避部分设备 Compose 内嵌远程 WebView 不渲染的问题。
 */
class ElecActivity : ComponentActivity() {

    private val vm: ElecViewModel by viewModels {
        viewModelFactory { ElecViewModel((application as KcbApplication).container.yktRepository) }
    }

    private lateinit var palette: WebChromePalette
    private var webView: WebView? = null
    private lateinit var webContainer: FrameLayout
    private lateinit var loadingView: LinearLayout
    private lateinit var errorView: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var pageErrorView: LinearLayout
    private lateinit var pageErrorText: TextView
    private var loadedUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = resolveWebChromePalette()
        buildContent()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (pageErrorView.visibility != View.VISIBLE && wv?.canGoBack() == true) {
                    wv.goBack()
                } else {
                    finish()
                }
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.uiState.collect { render(it) }
            }
        }
        vm.enter()
    }

    override fun onDestroy() {
        destroyWebViewSafely(webView)
        webView = null
        super.onDestroy()
    }

    private fun buildContent() {
        val chrome = createWebChromeViews("宿舍电费", palette)
        webContainer = chrome.webContainer

        // 加载中覆盖层
        loadingView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(palette.background)
            addView(ProgressBar(this@ElecActivity), LinearLayout.LayoutParams(dpToPx(32), dpToPx(32)))
            val tv = TextView(this@ElecActivity).apply {
                text = "正在校验登录状态…"
                textSize = 13f
                setTextColor(palette.onSurfaceVariant)
            }
            addView(
                tv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dpToPx(8) },
            )
        }
        chrome.root.addView(loadingView, FrameLayout.LayoutParams(-1, -1))

        // 致命错误覆盖层（登录态失效等）
        errorText = TextView(this)
        errorView = makeErrorOverlay(errorText) { vm.retry() }
        chrome.root.addView(errorView, FrameLayout.LayoutParams(-1, -1))

        // 页内错误覆盖层（主框架加载失败；WebView 保留在背景）
        pageErrorText = TextView(this)
        pageErrorView = makeErrorOverlay(pageErrorText) { vm.retry() }
        chrome.root.addView(pageErrorView, FrameLayout.LayoutParams(-1, -1))

        setContentView(chrome.root)

        loadingView.visibility = View.VISIBLE
        errorView.visibility = View.GONE
        pageErrorView.visibility = View.GONE
    }

    private fun makeErrorOverlay(tv: TextView, onRetry: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(palette.background)
            tv.setTextColor(palette.onBackground)
            tv.gravity = Gravity.CENTER
            addView(tv, LinearLayout.LayoutParams(-2, -2))
            val btn = Button(this@ElecActivity).apply {
                text = "重试"
                setOnClickListener { onRetry() }
            }
            addView(btn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpToPx(12) })
        }

    private fun render(state: ElecUiState) {
        loadingView.visibility = if (state.loading) View.VISIBLE else View.GONE
        if (state.error != null) {
            errorText.text = state.error
            errorView.visibility = View.VISIBLE
        } else {
            errorView.visibility = View.GONE
        }
        if (state.pageError != null) {
            pageErrorText.text = state.pageError
            pageErrorView.visibility = View.VISIBLE
        } else {
            pageErrorView.visibility = View.GONE
        }
        val url = state.url
        if (url != null && url != loadedUrl) {
            loadedUrl = url
            ensureWebView(url)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(url: String) {
        destroyWebViewSafely(webView)
        val wv = WebView(this).apply {
            settings.apply {
                @Suppress("DEPRECATION")
                savePassword = false
                javaScriptEnabled = true
                javaScriptCanOpenWindowsAutomatically = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                @Suppress("DEPRECATION")
                databaseEnabled = true
                // 官方 UA 后缀：校付宝/瑞数可能按 UA 判别宿主环境
                userAgentString = "$userAgentString lzdx_ua JHZF_LZDXAPP"
            }
            clearCache(true)
            clearFormData()
            clearHistory()
            // 校付宝会话 + CAS 登录链都靠 Cookie；跨域重定向链需要第三方 Cookie
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    if (BuildConfig.DEBUG && (
                            msg.messageLevel() == ConsoleMessage.MessageLevel.WARNING ||
                                msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR
                            )
                    ) {
                        val src = msg.sourceId()?.substringAfterLast('/')
                        Log.w(TAG, "console[${msg.messageLevel()}] ${msg.message()} (@$src:${msg.lineNumber()})")
                    }
                    return true
                }

                override fun onReceivedTitle(view: WebView, title: String?) {
                    webDebugLog(TAG, "onReceivedTitle: $title url=${redactUrlForLog(view.url)}")
                }
            }
            webViewClient = object : WebViewClient() {
                // 瑞数挑战死循环检测：按 host+path（去 query）计主框架连续 4xx。
                private var lastHttpErrorKey: String? = null
                private var httpErrorCount = 0

                private fun hostPath(raw: String?): String? = raw?.let {
                    runCatching {
                        val u = it.toUri()
                        "${u.host.orEmpty()}${u.path.orEmpty()}"
                    }.getOrNull()
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val u = request.url
                    val str = u.toString()
                    // 微信 MWEB 收银台：必须带校付宝 Referer，否则微信侧直接报错页
                    if (str.startsWith(WX_MWEB_PREFIX)) {
                        webDebugLog(TAG, "shouldOverride→MWEB带Referer: ${redactUrlForLog(str)}")
                        view.loadUrl(str, WX_MWEB_HEADERS)
                        return true
                    }
                    // 非 http(s) scheme（支付唤起/拨号等）：安全校验后交由外部应用
                    if (u.scheme != "http" && u.scheme != "https") {
                        webDebugLog(TAG, "shouldOverride→外部协议: ${u.scheme}")
                        openExternalUriSafely(u)
                        return true
                    }
                    webDebugLog(TAG, "shouldOverride→页内加载: ${redactUrlForLog(str)}")
                    return false
                }

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    // res.wx.qq.com 的 jweixin 在非微信环境下会阻塞渲染且无需执行，直接置空返回
                    if (request.url.host == "res.wx.qq.com" &&
                        request.url.path.orEmpty().startsWith("/open/js/jweixin")
                    ) {
                        webDebugLog(TAG, "拦截 jweixin")
                        return WebResourceResponse("text/javascript", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    webDebugLog(TAG, "onPageStarted: ${redactUrlForLog(url)}")
                    if (hostPath(url) != lastHttpErrorKey) {
                        lastHttpErrorKey = null
                        httpErrorCount = 0
                    }
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    webDebugLog(TAG, "onPageFinished: ${redactUrlForLog(url)} title=${view.title}")
                    view.evaluateJavascript(ANTI_GPU_LAYER_JS, null)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    webDebugLog(
                        TAG,
                        "onReceivedError main=${request.isForMainFrame} code=${error.errorCode} url=${redactUrlForLog(request.url.toString())}",
                    )
                    if (request.isForMainFrame) {
                        vm.onPageError("页面加载失败，请检查网络后重试")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse,
                ) {
                    val code = errorResponse.statusCode
                    webDebugLog(
                        TAG,
                        "onReceivedHttpError main=${request.isForMainFrame} status=$code url=${redactUrlForLog(request.url.toString())}",
                    )
                    if (!request.isForMainFrame) return
                    if (code in 400..499) {
                        val key = hostPath(request.url.toString())
                        if (key == lastHttpErrorKey) {
                            httpErrorCount++
                        } else {
                            lastHttpErrorKey = key
                            httpErrorCount = 1
                        }
                        if (httpErrorCount >= 3) {
                            httpErrorCount = 0
                            vm.onPageError("页面防护校验未通过，请重试")
                        }
                    }
                }

                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: SslError,
                ) {
                    // 保留宿舍电费原有的证书放行，不纳入全局 SSL 调试开关。
                    webDebugLog(TAG, "onReceivedSslError→proceed: ${redactUrlForLog(error.url)} primary=${error.primaryError}")
                    handler.proceed()
                }
            }
        }
        webContainer.addView(wv, FrameLayout.LayoutParams(-1, -1))
        webView = wv
        webDebugLog(TAG, "loadUrl: ${redactUrlForLog(url)}")
        wv.loadUrl(url)
    }
}
