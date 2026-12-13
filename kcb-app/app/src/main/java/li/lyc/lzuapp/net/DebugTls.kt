package li.lyc.lzuapp.net

import android.annotation.SuppressLint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.WeakHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * 显式开启、仅当前进程有效的 TLS 调试策略。普通客户端完全保留自身 TLS 配置；
 * 调试客户端使用隔离的连接池，关闭时取消其请求并丢弃连接，不能污染安全连接池。
 */
object DebugTls {
    private val state = MutableStateFlow(false)
    val enabled = state.asStateFlow()
    private val clients = WeakHashMap<OkHttpClient, OkHttpClient>()
    private var debugConnectionPool: ConnectionPool? = null
    private var debugDispatcher: Dispatcher? = null
    @Volatile private var generation = 0L
    private val systemSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val systemHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()

    /** Android 侧用此回调清理 WebView 的证书放行缓存。 */
    var onDisabled: () -> Unit = {}

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private val debugTrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val debugSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(debugTrustManager), SecureRandom())
        }.socketFactory
    }

    @SuppressLint("BadHostnameVerifier")
    private val debugHostnameVerifier = HostnameVerifier { _, _ -> true }

    @Synchronized
    fun setEnabled(value: Boolean) {
        if (value == state.value) return
        generation++
        // URLConnection（含地图瓦片）与 OkHttp 使用同一开关；不修改系统外部进程。
        HttpsURLConnection.setDefaultSSLSocketFactory(if (value) debugSocketFactory else systemSocketFactory)
        HttpsURLConnection.setDefaultHostnameVerifier(if (value) debugHostnameVerifier else systemHostnameVerifier)
        state.value = value
        if (!value) {
            debugDispatcher?.let { dispatcher ->
                dispatcher.cancelAll()
                dispatcher.executorService.shutdown()
            }
            debugConnectionPool?.evictAll()
            debugDispatcher = null
            debugConnectionPool = null
            clients.clear()
            onDisabled()
        }
    }

    @Synchronized
    internal fun newCall(client: OkHttpClient, request: Request): Call {
        val transport = if (!state.value) client else clients.getOrPut(client) {
            val session = generation
            val pool = debugConnectionPool ?: ConnectionPool().also { debugConnectionPool = it }
            val dispatcher = debugDispatcher ?: Dispatcher().also { debugDispatcher = it }
            client.newBuilder()
                .sslSocketFactory(debugSocketFactory, debugTrustManager)
                .hostnameVerifier(debugHostnameVerifier)
                .connectionPool(pool)
                .dispatcher(dispatcher)
                .addInterceptor { chain ->
                    if (!state.value || session != generation) throw IOException("不安全的 SSL 调试会话已结束")
                    chain.proceed(chain.request())
                }
                .build()
        }
        return transport.newCall(request)
    }

    /** 显式覆盖可能曾在调试模式下创建的 URLConnection 的默认值。 */
    @Synchronized
    fun configure(connection: HttpsURLConnection) {
        connection.sslSocketFactory = if (state.value) debugSocketFactory else systemSocketFactory
        connection.hostnameVerifier = if (state.value) debugHostnameVerifier else systemHostnameVerifier
    }
}

fun OkHttpClient.newDebugTlsCall(request: Request): Call = DebugTls.newCall(this, request)
