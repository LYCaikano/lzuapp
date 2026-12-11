package li.lyc.lzuapp.net

import android.annotation.SuppressLint
import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.WeakHashMap

open class DebugWebViewClient : WebViewClient() {
    @SuppressLint("WebViewClientOnReceivedSslError")
    final override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        // 仅用于原本采用严格校验的邮箱正文网页；已有专用放行的校园网/电费/收银台不使用此类。
        if (DebugTls.enabled.value) {
            bypassedViews[view] = Unit
            handler.proceed()
        } else {
            handler.cancel()
        }
    }

    companion object {
        private val bypassedViews = WeakHashMap<WebView, Unit>()

        /** 必须在主线程调用；不自动重载支付表单，以免重复提交。 */
        fun clearDebugSessions() {
            bypassedViews.keys.toList().forEach { view ->
                view.stopLoading()
                view.clearSslPreferences()
                view.loadUrl("about:blank")
            }
            bypassedViews.clear()
        }
    }
}
