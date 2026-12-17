package li.lyc.lzuapp

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.room.Room
import com.amap.api.location.AMapLocationClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import li.lyc.lzuapp.data.AuthStore
import li.lyc.lzuapp.data.SignPhotoLibrary
import li.lyc.lzuapp.data.api.CoremailApi
import li.lyc.lzuapp.data.api.EvalRequestGate
import li.lyc.lzuapp.data.api.FdmApi
import li.lyc.lzuapp.data.api.FdmApp
import li.lyc.lzuapp.data.api.JwqeApi
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.YktApi
import li.lyc.lzuapp.data.db.AppDatabase
import li.lyc.lzuapp.data.repo.CourseRepository
import li.lyc.lzuapp.data.repo.EvalRepository
import li.lyc.lzuapp.data.repo.EvalSafetyStore
import li.lyc.lzuapp.data.repo.FdmRepository
import li.lyc.lzuapp.data.repo.FdmSignRepository
import li.lyc.lzuapp.data.repo.GradeRepository
import li.lyc.lzuapp.data.repo.MailRepository
import li.lyc.lzuapp.data.repo.NetRepository
import li.lyc.lzuapp.data.repo.UpdateRepository
import li.lyc.lzuapp.data.repo.YktRepository
import li.lyc.lzuapp.net.DebugTls
import li.lyc.lzuapp.net.DebugWebViewClient
import okhttp3.OkHttpClient
import org.osmdroid.config.Configuration
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class KcbApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // 默认安全校验；调试模式不持久化，WebView 清理回到主线程执行。
        DebugTls.onDisabled = {
            Handler(mainLooper).post {
                DebugWebViewClient.clearDebugSessions()
            }
        }
        container = AppContainer(this)
    }

    companion object {
        private val amapPrivacyInitialized = AtomicBoolean(false)
        private val osmdroidInitialized = AtomicBoolean(false)

        /**
         * 延迟到首次进入查寝地图前初始化 osmdroid，避免冷启动主线程读取 SharedPreferences 与扫描外部存储目录。
         */
        fun ensureOsmdroidConfigured(context: Context) {
            if (osmdroidInitialized.compareAndSet(false, true)) {
                val app = context.applicationContext
                Configuration.getInstance().apply {
                    load(app, app.getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
                    userAgentValue =
                        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                }
            }
        }

        /**
         * 延迟到用户同意用户协议后、实际使用高德定位 SDK 前再调用隐私合规接口，
         * 避免未同意协议的冷启动阶段过早初始化第三方定位 SDK。
         */
        fun ensureAmapPrivacyAgreed(context: Context) {
            if (amapPrivacyInitialized.compareAndSet(false, true)) {
                runCatching {
                    val app = context.applicationContext
                    AMapLocationClient.updatePrivacyShow(app, true, true)
                    AMapLocationClient.updatePrivacyAgree(app, true)
                }.onFailure {
                    amapPrivacyInitialized.set(false)
                }
            }
        }
    }
}

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val authStore: AuthStore = AuthStore(appContext)

    /** 全应用共享的底层 OkHttpClient（按需初始化，复用连接池与调度线程池）。 */
    private val baseHttpClient: OkHttpClient by lazy { LzuApi.defaultClient() }

    /** 通用图片拉取客户端（与 API 共享连接池，并走 DebugTls 统一管理）。 */
    val imageClient: OkHttpClient get() = baseHttpClient

    val api: LzuApi by lazy { LzuApi(baseHttpClient) }
    val database: AppDatabase by lazy {
        Room.databaseBuilder(
            appContext,
            AppDatabase::class.java,
            "kcb.db",
        ).addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4).build()
    }
    val repository: CourseRepository by lazy {
        CourseRepository(appContext, api, authStore, database).apply {
            // 退出登录时统一清理跨模块内存会话、本地签到照片与 WebView Cookie，防止换号串数据。
            onLogoutCleanup = {
                if (fdmRepositoryDelegate.isInitialized()) runCatching { fdmRepository.logout() }
                if (fdmSignRepositoryDelegate.isInitialized()) runCatching { fdmSignRepository.logout() }
                if (mailRepositoryDelegate.isInitialized()) runCatching { mailRepository.clearSession() }
                withContext(Dispatchers.IO) {
                    runCatching { SignPhotoLibrary(appContext).clearAll() }
                    runCatching { File(appContext.cacheDir, "sign").listFiles()?.forEach { it.delete() } }
                }
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        val cm = CookieManager.getInstance()
                        cm.removeAllCookies(null)
                        cm.flush()
                    }
                    runCatching { WebStorage.getInstance().deleteAllData() }
                }
            }
        }
    }

    val yktApi: YktApi by lazy { YktApi(YktApi.defaultClient(baseHttpClient)) }
    val yktRepository: YktRepository by lazy { YktRepository(authStore, api, yktApi, repository) }

    private val evalSafety: EvalSafetyStore by lazy { EvalSafetyStore(appContext) }
    val jwqeApi: JwqeApi by lazy {
        JwqeApi(
            client = JwqeApi.defaultClient(baseHttpClient),
            gate = EvalRequestGate(evalSafety),
        )
    }
    val evalRepository: EvalRepository by lazy { EvalRepository(authStore, api, jwqeApi, repository, evalSafety) }

    private fun configureFdmDebug(api: FdmApi): FdmApi = api.apply {
        // fdm 调试日志落盘（>64KB 自动截断）；仅 debug 包启用，release 下 sink 保持 null
        if (BuildConfig.DEBUG) {
            val logLock = Any()
            debugSink = { msg ->
                synchronized(logLock) {
                    runCatching {
                        val f = File(appContext.filesDir, "fdm_debug.log")
                        if (f.length() > 64 * 1024) f.writeText("")
                        f.appendText(
                            "${SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())} $msg\n",
                        )
                    }
                }
            }
        }
    }
    val fdmApi: FdmApi by lazy { configureFdmDebug(FdmApi(baseHttpClient, FdmApp.ATTENDANCE)) }
    private val fdmRepositoryDelegate = lazy { FdmRepository(authStore, api, fdmApi, repository) }
    val fdmRepository: FdmRepository by fdmRepositoryDelegate

    val fdmSignApi: FdmApi by lazy { configureFdmDebug(FdmApi(baseHttpClient, FdmApp.SIGN)) }
    private val fdmSignRepositoryDelegate = lazy {
        FdmSignRepository(authStore, api, fdmSignApi, repository)
    }
    val fdmSignRepository: FdmSignRepository by fdmSignRepositoryDelegate

    val netRepository: NetRepository by lazy { NetRepository(appContext, authStore) }
    val gradeRepository: GradeRepository by lazy { GradeRepository(api, repository) }

    private val coremailApi: CoremailApi by lazy { CoremailApi(baseHttpClient) }
    private val mailRepositoryDelegate = lazy { MailRepository(api, repository, coremailApi) }
    val mailRepository: MailRepository by mailRepositoryDelegate

    val updateRepository: UpdateRepository by lazy { UpdateRepository(appContext, baseHttpClient) }
}
