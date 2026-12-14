package li.lyc.lzuapp.ui.ykt

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import li.lyc.lzuapp.KcbApplication
import li.lyc.lzuapp.data.repo.YktRepository

/**
 * 收银台（校园卡充值/缴费支付页）：纯 View 独立 Activity。
 * 拦截回调地址取 out_trade_no 后轮询查单，结果覆盖层提示成功/失败。
 */
@SuppressLint("SetJavaScriptEnabled")
class CashierActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "cashier_url"
        private const val TAG = "CashierWV"
    }

    private sealed interface State {
        data object Loading : State
        data object Polling : State
        data class Success(val info: String) : State
        data class Failed(val message: String) : State
    }

    private val repo by lazy { (application as KcbApplication).container.yktRepository }

    private lateinit var palette: WebChromePalette
    private var webView: WebView? = null
    private lateinit var webContainer: FrameLayout
    private lateinit var overlay: LinearLayout
    private lateinit var overlayProgress: ProgressBar
    private lateinit var overlayText: TextView
    private lateinit var overlayButton: Button

    private var state: State = State.Loading
    private var pollJob: Job? = null
    private var expectedOrderNum: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrEmpty()) {
            finish()
            return
        }
        expectedOrderNum = runCatching { url.toUri().getQueryParameter("out_trade_no") }.getOrNull()
        palette = resolveWebChromePalette()
        buildContent()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (state is State.Loading && wv?.canGoBack() == true) wv.goBack() else finish()
            }
        })
        loadCashier(url)
    }

    override fun onDestroy() {
        pollJob?.cancel()
        destroyWebViewSafely(webView)
        webView = null
        super.onDestroy()
    }

    private fun buildContent() {
        // 结果覆盖层（轮询中/成功/失败）
        overlayText = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(palette.onBackground)
        }
        overlayProgress = ProgressBar(this)
        overlayButton = Button(this).apply {
            setOnClickListener { finish() }
        }
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(palette.background)
            visibility = View.GONE
            addView(overlayProgress, LinearLayout.LayoutParams(dpToPx(32), dpToPx(32)))
            addView(overlayText, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpToPx(12) })
            addView(overlayButton, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpToPx(16) })
        }
        val chrome = installWebChromeContent("收银台", palette) { root ->
            root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        }
        webContainer = chrome.webContainer
    }

    private fun render() {
        when (val s = state) {
            is State.Loading -> overlay.visibility = View.GONE
            is State.Polling -> {
                overlayText.text = "正在确认支付结果…"
                overlayProgress.visibility = View.VISIBLE
                overlayButton.visibility = View.GONE
                overlay.visibility = View.VISIBLE
            }
            is State.Success -> {
                overlayText.text = s.info
                overlayProgress.visibility = View.GONE
                overlayButton.text = "完成"
                overlayButton.visibility = View.VISIBLE
                overlay.visibility = View.VISIBLE
            }
            is State.Failed -> {
                overlayText.text = s.message
                overlayProgress.visibility = View.GONE
                overlayButton.text = "返回"
                overlayButton.visibility = View.VISIBLE
                overlay.visibility = View.VISIBLE
            }
        }
    }

    private fun pollOrder(orderNum: String) {
        if (expectedOrderNum != null && orderNum != expectedOrderNum) return
        pollJob?.cancel()
        state = State.Polling
        render()
        pollJob = lifecycleScope.launch {
            repeat(30) {
                when (val r = repo.rechargeResult(orderNum)) {
                    is YktRepository.YktResult.Ok -> when (r.data.field("Status")) {
                        "2" -> {
                            val money = r.data.field("WalletMoney")
                            state = State.Success(
                                if (money != null) "充值成功，当前余额 $money 元" else "充值成功",
                            )
                            render()
                            return@launch
                        }
                        "3" -> {
                            state = State.Failed("充值失败或已取消")
                            render()
                            return@launch
                        }
                    }
                    is YktRepository.YktResult.Err -> { /* 轮询继续 */ }
                }
                delay(1000)
            }
            state = State.Failed("暂未查询到支付结果，请稍后在账单中确认")
            render()
        }
    }

    private fun loadCashier(url: String) {
        // 收银台地址来自下单响应：仅允许白名单域，防任意 URL 在 JS 开启的 WebView 里加载
        if (!isAllowedCashierUrl(url.toUri())) {
            Toast.makeText(this, "收银台地址异常", Toast.LENGTH_SHORT).show()
            state = State.Failed("收银台地址异常，请返回重试")
            render()
            return
        }
        val wv = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val u = request.url
                    // 拦截充值回调：取 out_trade_no 查单
                    if (u.toString().startsWith(RECHARGE_CALLBACK)) {
                        val orderNum = u.getQueryParameter("out_trade_no")
                        if (!orderNum.isNullOrEmpty()) pollOrder(orderNum)
                        else {
                            state = State.Failed("未能获取支付订单号")
                            render()
                        }
                        return true
                    }
                    // 非 http(s) scheme（微信/支付宝唤起、拨号等）：安全校验后外部打开
                    if (u.scheme != "http" && u.scheme != "https") {
                        openExternalUriSafely(u)
                        return true
                    }
                    // 微信 MWEB 收银台：必须带校付宝 Referer 加载，否则微信侧直接报错页
                    if (u.toString().startsWith(WX_MWEB_PREFIX)) {
                        view.loadUrl(u.toString(), WX_MWEB_HEADERS)
                        return true
                    }
                    // 非白名单 host 一律拦截（JS 开启的 WebView 不放行任意 URL）
                    if (!isAllowedCashierUrl(u)) {
                        Toast.makeText(this@CashierActivity, "已拦截非支付相关页面", Toast.LENGTH_SHORT).show()
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (url?.startsWith(RECHARGE_CALLBACK) == true) {
                        val orderNum = url.toUri().getQueryParameter("out_trade_no")
                        if (!orderNum.isNullOrEmpty()) pollOrder(orderNum)
                    }
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript(ANTI_GPU_LAYER_JS, null)
                }
            }
        }
        webContainer.addView(wv, FrameLayout.LayoutParams(-1, -1))
        webView = wv
        if (url.startsWith(WX_MWEB_PREFIX)) {
            wv.loadUrl(url, WX_MWEB_HEADERS)
        } else {
            wv.loadUrl(url)
        }
        webDebugLog(TAG, "cashier loaded: ${redactUrlForLog(url)}")
    }
}
