package li.lyc.lzuapp.data.repo

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import li.lyc.lzuapp.data.AuthStore
import li.lyc.lzuapp.data.api.ApiException
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.model.CourseData
import li.lyc.lzuapp.data.db.AppDatabase
import li.lyc.lzuapp.data.db.CourseEntity
import li.lyc.lzuapp.data.db.SemesterEntity
import li.lyc.lzuapp.ui.schedule.sectionRange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

sealed interface LoginResult {
    data class Success(val userName: String, val college: String) : LoginResult
    data class NeedCaptcha(val sessionId: String) : LoginResult
    data class Failed(val message: String, val reason: SyncFailReason = SyncFailReason.OTHER) : LoginResult
}

sealed interface CourseRefreshResult {
    data object AwaitingDecision : CourseRefreshResult
}

sealed interface SyncResult : CourseRefreshResult {
    data object Success : SyncResult
    data class Failed(val message: String, val reason: SyncFailReason = SyncFailReason.OTHER) : SyncResult
}

/** 同步失败原因分类（用于 UI 状态提示） */
enum class SyncFailReason { LOGIN, NETWORK, OTHER }

/** 清理服务端错误信息的 code 前缀（如 "0: 失败" -> "失败"），避免 UI 显示奇怪字符 */
private fun cleanMsg(msg: String?, fallback: String = "网络错误"): String =
    msg?.replace(Regex("^\\d+:\\s*"), "")?.ifBlank { null } ?: fallback

class CourseRepository(
    private val context: Context,
    private val api: LzuApi,
    private val authStore: AuthStore,
    private val db: AppDatabase,
) {

    // ---------- 登录 ----------

    private val authMutex = Mutex()
    private val authGeneration = AtomicLong(0)

    private fun sameAccountSession(expected: AuthStore.AuthState, current: AuthStore.AuthState): Boolean =
        expected.username == current.username && expected.password == current.password &&
            expected.deviceId == current.deviceId && expected.loginToken == current.loginToken &&
            expected.gatewayToken == current.gatewayToken

    private fun staleLoginResult() = LoginResult.Failed("登录操作已过期，请重试", SyncFailReason.LOGIN)

    /** 第一步：账号密码登录。整个认证与最终快照提交在同一认证锁内完成。 */
    suspend fun login(
        username: String,
        password: String,
        expectedSession: AuthStore.AuthState? = null,
    ): LoginResult {
        val generation = authGeneration.get()
        return authMutex.withLock {
            if (generation != authGeneration.get()) return@withLock staleLoginResult()
            if (expectedSession != null && !sameAccountSession(expectedSession, authStore.current())) {
                return@withLock staleLoginResult()
            }
            loginLocked(username.trim(), password, generation, expectedSession)
        }
    }

    private suspend fun loginLocked(
        username: String,
        password: String,
        generation: Long,
        expectedSession: AuthStore.AuthState?,
    ): LoginResult {
        val isInteractive = expectedSession == null
        val deviceId = expectedSession?.deviceId?.ifEmpty { UUID.randomUUID().toString() } ?: ensureDeviceId()
        // 只有交互登录需要预存凭据供短信完成步骤使用；静默登录成功时才原子提交完整快照。
        if (isInteractive) authStore.saveCredentials(username, password, deviceId)
        return authenticate(
            username = username,
            password = password,
            deviceId = deviceId,
            saveSessionOnChallenge = isInteractive,
            generation = generation,
        )
    }

    private suspend fun loginForRefresh(expected: AuthStore.AuthState): LoginResult =
        login(expected.username, expected.password, expectedSession = expected)

    /** 重新认证仅允许当前学号，成功前不覆盖已保存的密码或登录令牌。 */
    suspend fun reauthenticate(username: String, password: String): LoginResult {
        val generation = authGeneration.get()
        return authMutex.withLock {
            if (generation != authGeneration.get()) return@withLock staleLoginResult()
            val current = authStore.current()
            if (current.username.isBlank() || username.trim() != current.username) {
                return@withLock LoginResult.Failed("重新认证仅支持当前学号，不能直接更换账号", SyncFailReason.LOGIN)
            }
            val deviceId = ensureDeviceId()
            authenticate(
                username = current.username,
                password = password,
                deviceId = deviceId,
                saveSessionOnChallenge = false,
                generation = generation,
            )
        }
    }

    private suspend fun authenticate(
        username: String,
        password: String,
        deviceId: String,
        saveSessionOnChallenge: Boolean,
        generation: Long,
    ): LoginResult = api.login(username, password, deviceId).fold(
        onSuccess = { data ->
            if (!data.loginToken.isNullOrEmpty() && !data.gatewayToken.isNullOrEmpty()) {
                completeLogin(
                    username = username,
                    password = password,
                    deviceId = deviceId,
                    loginToken = data.loginToken,
                    gatewayToken = data.gatewayToken,
                    generation = generation,
                )
            } else {
                val sessionId = data.sessionId.orEmpty()
                if (sessionId.isBlank()) {
                    LoginResult.Failed("登录服务未返回短信验证会话，请稍后重试", SyncFailReason.LOGIN)
                } else {
                    if (generation != authGeneration.get()) return@fold staleLoginResult()
                    if (saveSessionOnChallenge) authStore.saveSessionId(sessionId)
                    LoginResult.NeedCaptcha(sessionId)
                }
            }
        },
        onFailure = { e ->
            if (e is CancellationException) throw e
            Log.e("Kcb", "login failed", e)
            // 登录错误详情落盘仅 debug 包（含堆栈/服务端报错，release 完全不写）
            if (li.lyc.lzuapp.BuildConfig.DEBUG) runCatching {
                // 超过 64KB 截断重写，防止无限增长
                val f = context.getFileStreamPath("login_err.log")
                val mode = if (f != null && f.length() > 64 * 1024) Context.MODE_PRIVATE
                else Context.MODE_APPEND
                context.openFileOutput("login_err.log", mode).use {
                    it.write(("${System.currentTimeMillis()} ${e::class.java.name}: ${e.message}\n").toByteArray())
                    e.stackTraceToString().forEach { line ->
                        it.write((line + "\n").toByteArray())
                    }
                }
            }
            LoginResult.Failed(
                cleanMsg(e.message),
                if (e is java.io.IOException) SyncFailReason.NETWORK else SyncFailReason.OTHER,
            )
        },
    )

    /** 第二步：发送验证码 */
    suspend fun sendCaptcha(): Boolean {
        val s = authStore.current()
        if (s.sessionId.isBlank()) return false
        return api.sendPhoneCaptcha(s.deviceId, s.sessionId).fold(
            onSuccess = { it.code == 1 },
            onFailure = { false },
        )
    }

    suspend fun sendReauthenticationCaptcha(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        val s = authStore.current()
        return api.sendPhoneCaptcha(s.deviceId, sessionId).fold(
            onSuccess = { it.code == 1 },
            onFailure = { false },
        )
    }

    /** 第三步：提交验证码完成登录 */
    suspend fun verifyCaptcha(captcha: String): LoginResult {
        val generation = authGeneration.get()
        return authMutex.withLock {
            if (generation != authGeneration.get()) return@withLock staleLoginResult()
            val s = authStore.current()
            if (s.sessionId.isBlank()) {
                return@withLock LoginResult.Failed("短信验证会话已失效，请重新登录", SyncFailReason.LOGIN)
            }
            api.verifyPhoneCaptcha(s.deviceId, s.sessionId, captcha).fold(
                onSuccess = { data ->
                    if (!data.loginToken.isNullOrEmpty() && !data.gatewayToken.isNullOrEmpty()) {
                        completeLogin(
                            username = s.username,
                            password = s.password,
                            deviceId = s.deviceId,
                            loginToken = data.loginToken,
                            gatewayToken = data.gatewayToken,
                            generation = generation,
                        )
                    } else LoginResult.Failed("验证码验证失败")
                },
                onFailure = {
                    if (it is CancellationException) throw it
                    LoginResult.Failed(
                        cleanMsg(it.message),
                        if (it is java.io.IOException) SyncFailReason.NETWORK else SyncFailReason.OTHER,
                    )
                },
            )
        }
    }

    suspend fun verifyReauthentication(
        username: String,
        password: String,
        sessionId: String,
        captcha: String,
    ): LoginResult {
        val generation = authGeneration.get()
        return authMutex.withLock {
            if (generation != authGeneration.get()) return@withLock staleLoginResult()
            val current = authStore.current()
            if (current.username.isBlank() || username.trim() != current.username) {
                return@withLock LoginResult.Failed("重新认证仅支持当前学号，不能直接更换账号", SyncFailReason.LOGIN)
            }
            if (sessionId.isBlank()) {
                return@withLock LoginResult.Failed("短信验证会话已失效，请重新认证", SyncFailReason.LOGIN)
            }
            val deviceId = ensureDeviceId()
            api.verifyPhoneCaptcha(deviceId, sessionId, captcha).fold(
                onSuccess = { data ->
                    if (!data.loginToken.isNullOrEmpty() && !data.gatewayToken.isNullOrEmpty()) {
                        completeLogin(
                            username = current.username,
                            password = password,
                            deviceId = deviceId,
                            loginToken = data.loginToken,
                            gatewayToken = data.gatewayToken,
                            generation = generation,
                        )
                    } else LoginResult.Failed("验证码验证失败")
                },
                onFailure = {
                    if (it is CancellationException) throw it
                    LoginResult.Failed(
                        cleanMsg(it.message),
                        if (it is java.io.IOException) SyncFailReason.NETWORK else SyncFailReason.OTHER,
                    )
                },
            )
        }
    }

    private suspend fun completeLogin(
        username: String,
        password: String,
        deviceId: String,
        loginToken: String,
        gatewayToken: String,
        generation: Long,
    ): LoginResult {
        val info = fetchUserInfo(loginToken, gatewayToken)
        if (generation != authGeneration.get()) return staleLoginResult()
        currentCoroutineContext().ensureActive()
        authStore.saveAuthenticatedSnapshot(
            username = username,
            password = password,
            deviceId = deviceId,
            loginToken = loginToken,
            gatewayToken = gatewayToken,
            userInfo = info,
        )
        return LoginResult.Success(userName = info?.userName.orEmpty(), college = info?.college.orEmpty())
    }

    /** 拉取用户信息，最多等 8s；失败不阻塞登录，父协程取消继续向上传递。 */
    private suspend fun fetchUserInfo(
        loginToken: String,
        gatewayToken: String,
    ): AuthStore.UserInfoSnapshot? {
        val result = try {
            withTimeoutOrNull(8_000) { api.userInfo(loginToken, gatewayToken) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Kcb", "fetch user info failed", e)
            null
        }
        val u = result?.getOrElse {
            if (it is CancellationException) throw it
            null
        } ?: return null
        fun str(key: String): String =
            (u[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        return AuthStore.UserInfoSnapshot(
            userName = str("xm"),
            college = str("dwmc"),
            xykh = str("xykh"),
        )
    }

    /** 用当前登录态补拉用户信息；与认证、退出串行，避免旧信息在退出后落盘。 */
    suspend fun refreshUserInfo() {
        val generation = authGeneration.get()
        authMutex.withLock {
            if (generation != authGeneration.get()) return@withLock
            val s = authStore.current()
            if (!s.isLoggedIn) return@withLock
            val info = fetchUserInfo(s.loginToken, s.gatewayToken) ?: return@withLock
            if (generation != authGeneration.get()) return@withLock
            authStore.saveUserInfo(info.userName, info.college, info.xykh)
        }
    }

    private suspend fun ensureDeviceId(): String {
        val s = authStore.current()
        if (s.deviceId.isNotEmpty()) return s.deviceId
        val id = UUID.randomUUID().toString()
        authStore.saveCredentials(s.username, s.password, id)
        return id
    }

    // ---------- 课表 ----------

    /** 课程流（本地缓存） */
    fun observeCourses(): Flow<List<CourseEntity>> = db.courseDao().observeAll()

    fun observeSemester(): Flow<SemesterEntity?> = db.semesterDao().observe()

    // ---------- 隐藏系统课程（纯本地，不参与同步） ----------

    fun observeHidden(): Flow<List<li.lyc.lzuapp.data.db.HiddenCourseEntity>> =
        db.hiddenCourseDao().observeAll()

    /** 隐藏课程。weeks 含 0 = 全部周（清掉旧条目只留 0）；否则按周逐条写入 */
    suspend fun hideCourse(kch: String, weeks: Set<Int>) {
        if (weeks.isEmpty()) return
        if (0 in weeks) {
            db.hiddenCourseDao().deleteByKch(kch)
            db.hiddenCourseDao().insertAll(listOf(li.lyc.lzuapp.data.db.HiddenCourseEntity(kch, 0)))
        } else {
            db.hiddenCourseDao().insertAll(
                weeks.sorted().map { li.lyc.lzuapp.data.db.HiddenCourseEntity(kch, it) },
            )
        }
    }

    /** 取消隐藏指定周（0 = 取消"全部周"那条） */
    suspend fun unhideCourse(kch: String, weeks: Set<Int>) {
        weeks.forEach { db.hiddenCourseDao().delete(kch, it) }
    }

    /** 取消该课全部隐藏 */
    suspend fun unhideCourseAll(kch: String) = db.hiddenCourseDao().deleteByKch(kch)

    /** 当前学期键（学年, 学期序号），未知时为 null 分量 */
    suspend fun currentSemesterKey(): Pair<String?, Int?> =
        db.semesterDao().get().let { it?.xn to it?.xqm?.toIntOrNull() }

    /** 用本地校历补缺学期信息的自定义课（离线启动时也能正确归入当前学期） */
    suspend fun backfillMissingSemester() {
        val (xn, xqm) = currentSemesterKey()
        if (!xn.isNullOrEmpty() && xqm != null) db.courseDao().backfillCustomSemester(xn, xqm)
    }

    private val refreshMutex = Mutex()

    private data class CourseSnapshot(
        val semester: SemesterEntity?,
        val officialCourses: List<CourseEntity>,
        val customCourses: List<CourseEntity>,
    )

    private data class PendingCourseSync(
        val warning: CourseSyncWarning,
        val snapshot: CourseSnapshot,
        val generation: Long,
        val username: String,
    )

    private val pendingCourseSync = MutableStateFlow<PendingCourseSync?>(null)

    fun observeCourseSyncWarning(): Flow<CourseSyncWarning?> = pendingCourseSync.map { it?.warning }

    /** ST 票据仅可兑换一次：ensureAccessToken 必须串行，否则并发兑换会失败 */
    private val tokenMutex = Mutex()

    /**
     * 确保 access_token 有效，失效时自动重新认证。串行执行，等待中的调用在锁内复查 token 有效性避免重复兑换。
     * 优先轻量续约（现有 loginToken 直接换 ST）；loginToken 失效才完整重登录——
     * 每次 loginV2 都会累积服务端风控概率（20001 验证码），能少登就少登。
     */
    private suspend fun ensureAccessToken(): Result<String> = tokenMutex.withLock {
        val s = authStore.current()
        if (s.accessValid) return@withLock Result.success(s.accessToken)
        refreshAccessTokenLocked()
    }

    /**
     * 换 access_token（须在 tokenMutex 内调用）：
     * 1) 现有 loginToken/gatewayToken 直接 getSt + 兑换（轻量）；
     * 2) loginToken 失效（非网络错误）才走 loginV2 完整重登录；
     * 网络错误直接失败（重登录同样打不通，白耗一次风控额度）。
     */
    private suspend fun saveAccessTokenIfCurrent(expected: AuthStore.AuthState, accessToken: String): Boolean =
        authMutex.withLock {
            val current = authStore.current()
            if (!sameAccountSession(expected, current)) return@withLock false
            authStore.saveAccessToken(accessToken)
            true
        }

    private suspend fun refreshAccessTokenLocked(): Result<String> {
        val s = authStore.current()
        if (s.loginToken.isNotEmpty() && s.gatewayToken.isNotEmpty()) {
            // 轻量续约最多试 3 次：明确拿到 token 或确定 loginToken 已死（非网络错误）才停
            var lastErr: Throwable? = null
            var authDead = false
            for (attempt in 0..2) {
                val light = runCatching {
                    val st = api.getSt(s.loginToken, s.gatewayToken).getOrThrow()
                    api.accessTokenBySt(st).getOrThrow().accessToken.orEmpty()
                }
                val accessToken = light.getOrNull()
                if (!accessToken.isNullOrEmpty()) {
                    if (saveAccessTokenIfCurrent(s, accessToken)) return Result.success(accessToken)
                    return Result.failure(Exception("登录状态已变化"))
                }
                val e = light.exceptionOrNull() ?: continue
                if (e is CancellationException) throw e
                lastErr = e
                if (e !is java.io.IOException) {
                    authDead = true // 服务端明确拒绝（如 10004），重试无意义
                    break
                }
                if (attempt < 2) kotlinx.coroutines.delay(800) // 网络抖动稍候重试
            }
            if (!authDead && lastErr != null) return Result.failure(lastErr)
        }
        val relogin = loginForRefresh(s)
        if (relogin !is LoginResult.Success) {
            return Result.failure(
                if (relogin is LoginResult.Failed && relogin.reason == SyncFailReason.NETWORK)
                    java.io.IOException("无网络")
                else Exception("登录态失效")
            )
        }
        val cur = authStore.current()
        val st = api.getSt(cur.loginToken, cur.gatewayToken).getOrElse { return Result.failure(it) }
        val at = api.accessTokenBySt(st).getOrElse { return Result.failure(it) }
        val accessToken = at.accessToken.orEmpty()
        if (accessToken.isEmpty()) return Result.failure(Exception("未获取到 access_token"))
        if (!saveAccessTokenIfCurrent(cur, accessToken)) {
            return Result.failure(Exception("登录状态已变化"))
        }
        return Result.success(accessToken)
    }

    /**
     * 供成绩/邮箱等其它模块复用：确保有效 access_token（内部串行，轻量续约优先）。
     */
    suspend fun validAccessToken(): Result<String> = ensureAccessToken()

    /** access_token 被服务端拒绝（10004 等）时强制续约（跳过有效期缓存检查） */
    suspend fun forceAccessToken(): Result<String> = tokenMutex.withLock { refreshAccessTokenLocked() }

    /**
     * 静默更新：有有效 access_token 时直接同步；否则重新走登录流程。
     * 并发去重：已有刷新在进行时直接返回（ST 票据仅可兑换一次，避免双兑换失败）。
     * 失败不抛错（保留缓存），返回结果供 UI 提示。
     */
    suspend fun silentRefresh(): CourseRefreshResult {
        if (!refreshMutex.tryLock()) return SyncResult.Success
        try {
            return doRefresh()
        } finally {
            refreshMutex.unlock()
        }
    }

    /** 主动同步（带 UI 反馈，排队等待进行中的刷新） */
    suspend fun forceRefresh(): CourseRefreshResult = refreshMutex.withLock { doRefresh() }

    /**
     * 同步入口。登录态类失败（被挤掉/风控瞬态）时，间隔 500ms 后台静默重试一整轮，
     * 仍失败才把「登录状态失效」报给 UI（避免瞬态抖动误报）。
     */
    private suspend fun doRefresh(): CourseRefreshResult {
        if (pendingCourseSync.value != null) return CourseRefreshResult.AwaitingDecision
        val generation = authGeneration.get()
        val username = authStore.current().username
        val r = doRefreshOnce(generation, username)
        if (r is SyncResult.Failed && r.reason == SyncFailReason.LOGIN) {
            kotlinx.coroutines.delay(500)
            val retry = doRefreshOnce(generation, username)
            if (retry !is SyncResult.Failed) return retry
        }
        return r
    }

    private suspend fun doRefreshOnce(generation: Long, username: String): CourseRefreshResult {
        val s = authStore.current()
        if (!s.isLoggedIn) return SyncResult.Failed("未登录", SyncFailReason.LOGIN)
        if (generation != authGeneration.get() || s.username != username) return staleCourseSync()

        val token = if (s.accessValid) {
            s.accessToken
        } else {
            val r = ensureAccessToken()
            r.getOrElse {
                if (it is CancellationException) throw it
                return SyncResult.Failed(
                    if (it is java.io.IOException) "无网络" else "登录状态失效",
                    if (it is java.io.IOException) SyncFailReason.NETWORK else SyncFailReason.LOGIN,
                )
            }
        }

        // 先正常同步；接口报错（登录态被挤掉/风控/限流）时强制重新登录后重试一次。
        // 失败绝不吞掉报成功，也绝不因此清空本地缓存。
        val result = runCatching { syncCourses(token, generation, username) }.getOrElse { e ->
            if (e is CancellationException) throw e
            if (e is java.io.IOException) return SyncResult.Failed("无网络", SyncFailReason.NETWORK)
            if (generation != authGeneration.get()) return staleCourseSync()
            runCatching {
                val t = forceReauth().getOrThrow()
                syncCourses(t, generation, username)
            }.getOrElse { retryError ->
                if (retryError is CancellationException) throw retryError
                SyncResult.Failed(
                    if (retryError is java.io.IOException) "无网络" else "登录状态失效，请重新登录",
                    if (retryError is java.io.IOException) SyncFailReason.NETWORK else SyncFailReason.LOGIN,
                )
            }
        }
        if (result == SyncResult.Success) refreshUserInfo()
        return result
    }

    private fun staleCourseSync() = SyncResult.Failed("登录状态已变化，请重新同步", SyncFailReason.LOGIN)

    /** 强制重新认证并换取新 access_token（登录态被挤掉/失效时的自愈；轻量续约优先） */
    private suspend fun forceReauth(): Result<String> = tokenMutex.withLock {
        refreshAccessTokenLocked()
    }

    /** 手动刷新登录状态：重新登录并补拉用户信息（设置页刷新按钮） */
    suspend fun refreshLoginState(): SyncResult {
        val s = authStore.current()
        if (s.username.isEmpty()) return SyncResult.Failed("未登录", SyncFailReason.LOGIN)
        return when (val r = loginForRefresh(s)) {
            is LoginResult.Success -> SyncResult.Success
            is LoginResult.NeedCaptcha -> SyncResult.Failed("需要短信验证，请重新输入密码完成认证", SyncFailReason.LOGIN)
            is LoginResult.Failed -> SyncResult.Failed(r.message, r.reason)
        }
    }

    /**
     * 拉取课程并写库（保留自定义课程；课表页按当前学期过滤显示）。
     * 数据源（2026-08 实测校正）：
     * - 正式课：`getZdyCourse?zc=N` 按周拉取（官方 H5 周视图数据源），条目带完整 week 模式，
     *   kch 无唯一性（多为 "0"）→ 用内容哈希生成确定性本地主键，跨周去重。
     * - 自定义课：`getKcXxByKcmc`（真实 kch / color / create_user_id）。
     */
    private suspend fun syncCourses(token: String, generation: Long, username: String): CourseRefreshResult {
        val xlxx = api.getXlxx(token).getOrElse {
            if (it is CancellationException) throw it
            null
        }

        // 自定义课（真实 kch/颜色/创建人）
        val customRemote = api.getCourses(token).getOrThrow()

        // 正式课：逐周拉取（服务端无全量接口）。限流并发 4——串行 20+ 次请求在弱网下
        // 会逼近 access_token 的 120s 寿命红线；任一周失败整轮抛错走自愈，
        // 绝不用半拉子数据覆盖本地缓存。
        val totalWeeks = xlxx?.zzs?.toIntOrNull()?.takeIf { it > 0 } ?: 20
        val officialByKey = java.util.concurrent.ConcurrentHashMap<String, CourseData>()
        coroutineScope {
            val permits = Semaphore(4)
            (1..totalWeeks).map { zc ->
                async {
                    permits.withPermit {
                        api.getWeekCourses(token, zc).getOrThrow().forEach { c ->
                            // 自定义课若也出现在周视图里，以 getKcXxByKcmc 的为准（有真实 kch/颜色）
                            if (c.createUserId == null) officialByKey.putIfAbsent(officialKey(c), c)
                        }
                    }
                }
            }.forEach { it.await() }
        }

        val snapshot = CourseSnapshot(
            semester = xlxx?.takeIf { !it.xn.isNullOrBlank() && it.xqm?.toIntOrNull() != null }?.let {
                SemesterEntity(
                    xn = it.xn,
                    xqm = it.xqm,
                    xq = it.xq,
                    currentWeek = it.dqrqszzc?.toIntOrNull() ?: 1,
                    totalWeeks = totalWeeks,
                    semesterStart = it.ksrq,
                )
            },
            officialCourses = officialByKey.map { (key, c) ->
                CourseEntity(
                    // 正式课 kch 服务端不具备唯一性（多为 "0"）：内容哈希做主键，跨同步稳定
                    kch = "off_" + md5(key),
                    kcmc = c.kcmc.orEmpty(),
                    jsxm = c.jsxm,
                    jc = c.jc ?: "00000000000000",
                    skjsl = c.skjsl,
                    skxql = c.skxql?.toIntOrNull() ?: 1,
                    week = normalizeWeek(c.week),
                    bs = c.bs ?: "1",
                    xykh = c.xykh,
                    xn = c.xn,
                    xqm = c.xqm,
                    status = c.status ?: 1,
                    color = c.color,
                    skjc = c.skjc,
                    xf = c.xf,
                    weekFb = c.weekFb,
                    // kcrq 是"该周具体上课日期"（每次课一条），不是补课标记——必须置空，
                    // 否则会被 inWeek() 当成单次补课课处理
                    kcrq = null,
                    createUserId = null,
                    isCustom = false,
                )
            },
            customCourses = customRemote.map { c ->
                CourseEntity(
                    kch = c.kch ?: UUID.randomUUID().toString(),
                    kcmc = c.kcmc.orEmpty(),
                    jsxm = c.jsxm,
                    jc = c.jc ?: "00000000000000",
                    skjsl = c.skjsl,
                    skxql = c.skxql?.toIntOrNull() ?: 1,
                    week = c.week.orEmpty(),
                    bs = c.bs ?: "1",
                    xykh = c.xykh,
                    xn = c.xn,
                    xqm = c.xqm,
                    status = c.status ?: 1,
                    color = c.color,
                    skjc = c.skjc,
                    xf = c.xf,
                    weekFb = c.weekFb,
                    kcrq = c.kcrq,
                    // 服务端自定义课：创建人 = 当前学号（官方 App 添加的课本端可编辑/删除）
                    createUserId = c.createUserId,
                    isCustom = c.createUserId == username,
                )
            },
        )

        // 比较发生在任何写入之前；需要确认时，保留整个本地课表和校历。
        return authMutex.withLock {
            val current = authStore.current()
            if (generation != authGeneration.get() || !current.isLoggedIn || current.username != username) {
                return@withLock staleCourseSync()
            }

            val received = snapshot.officialCourses + snapshot.customCourses
            val warning = db.withTransaction {
                val cached = db.courseDao().getAll()
                val cachedSemester = db.semesterDao().get()
                val loss = findMassCourseLoss(cached, received, cachedSemester, snapshot.semester)
                if (loss == null) {
                    // 无本地基准且三路全空时仍走原有的空响应保护。
                    if (received.isEmpty() && snapshot.semester == null) {
                        throw ApiException("课表数据异常（空响应），已保留本地缓存")
                    }
                    val removed = coursesToRemoveAfterSync(cached, received, cachedSemester, snapshot.semester)
                    applyCourseSnapshot(snapshot, cached, removed)
                }
                loss
            }
            if (warning != null) {
                pendingCourseSync.value = PendingCourseSync(warning, snapshot, generation, username)
                CourseRefreshResult.AwaitingDecision
            } else {
                touchCourseSync()
                SyncResult.Success
            }
        }
    }

    suspend fun resolveCourseSync(warning: CourseSyncWarning, merge: Boolean): SyncResult =
        refreshMutex.withLock {
            authMutex.withLock auth@{
                val pending = pendingCourseSync.value
                val current = authStore.current()
                if (pending == null || pending.warning !== warning) {
                    return@auth SyncResult.Failed("本次同步已结束")
                }
                if (pending.generation != authGeneration.get() || !current.isLoggedIn ||
                    pending.username != current.username
                ) {
                    pendingCourseSync.value = null
                    return@auth staleCourseSync()
                }

                if (merge) {
                    try {
                        db.withTransaction {
                            val dao = db.courseDao()
                            val cached = dao.getAll()
                            val missingIds = warning.missingCourses.mapTo(HashSet()) { it.kch }
                            val retained = cached.filter { it.kch in missingIds && !it.retainedAfterMerge }
                                .map { it.copy(retainedAfterMerge = true) }
                            dao.upsertAll(retained)
                            applyCourseSnapshot(pending.snapshot, cached)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("Kcb", "merge course sync failed", e)
                        return@auth SyncResult.Failed("合并失败，请重试")
                    }
                    touchCourseSync()
                }
                pendingCourseSync.value = null
                SyncResult.Success
            }
        }

    /** 在 Room 事务内应用快照。合并时只新增或更新同步到的课程。 */
    private suspend fun applyCourseSnapshot(
        snapshot: CourseSnapshot,
        cachedCourses: List<CourseEntity>,
        coursesToRemove: List<CourseEntity> = emptyList(),
    ) {
        val dao = db.courseDao()
        snapshot.semester?.let { semester ->
            db.semesterDao().upsert(semester)
            val year = semester.xn
            val term = semester.xqm?.toIntOrNull()
            if (year != null && term != null) dao.backfillCustomSemester(year, term)
        }

        val customIds = cachedCourses.filter { it.isCustom }.mapTo(HashSet()) { it.kch }
        val customEntities = snapshot.customCourses.map { course ->
            if (course.kch in customIds) course.copy(isCustom = true) else course
        }
        dao.upsertAll(snapshot.officialCourses + customEntities)
        coursesToRemove.forEach { dao.deleteByKch(it.kch) }
        // 本地补传成功后，以同学期的云端自定义课为准清理重复的 local* 副本。
        if (customEntities.isNotEmpty()) {
            val remoteKeys = customEntities.map { CourseKey(it.kcmc, it.skxql, it.jc, it.xn, it.xqm) }.toSet()
            dao.getCustomCourses().filter {
                it.kch.startsWith("local") &&
                    CourseKey(it.kcmc, it.skxql, it.jc, it.xn, it.xqm) in remoteKeys
            }.forEach { dao.deleteByKch(it.kch) }
        }
    }

    private suspend fun touchCourseSync() {
        try {
            authStore.touchSync()
        } catch (e: java.io.IOException) {
            Log.w("Kcb", "could not record course sync time", e)
        }
    }

    /** 正式课内容去重键（kcrq 每次课不同，不参与；week 归一化后参与） */
    private fun officialKey(c: CourseData): String = listOf(
        c.kcmc.orEmpty(), c.jsxm.orEmpty(), c.skxql.orEmpty(), c.jc.orEmpty(),
        normalizeWeek(c.week), c.bs.orEmpty(), c.skjsl.orEmpty(),
        c.xn.orEmpty(), c.xqm?.toString().orEmpty(),
    ).joinToString("|")

    /** week 归一化：",12,14," 与 "12,14" 统一为 "12,14"（空段/非数字丢弃，升序） */
    private fun normalizeWeek(week: String?): String =
        week.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }
            .distinct().sorted().joinToString(",")

    private fun md5(s: String): String =
        java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 课程去重键：同学期、同时间、同名视为同课 */
    private data class CourseKey(
        val kcmc: String,
        val skxql: Int,
        val jc: String,
        val xn: String?,
        val xqm: Int?,
    )

    // ---------- 自定义课程 ----------

    /**
     * 查询某天某节次范围内是否已有**自定义课程**（用于添加/编辑时冲突校验；编辑时排除自身）。
     * 与官方 H5 一致：只校验自定义课之间，正式课不参与冲突判定。
     * 按学期隔离：不同学期的同名同时段课程互不冲突。
     * [weeks] 非空时要求周次集合有交集才算冲突（错开周次/单双周的课互不冲突）。
     */
    suspend fun findConflict(
        day: Int,
        start: Int,
        end: Int,
        excludeKch: String? = null,
        xn: String? = null,
        xqm: Int? = null,
        weeks: Set<Int>? = null,
    ): CourseEntity? =
        observeCourses().first().firstOrNull { c ->
            c.isCustom && c.skxql == day && c.kch != excludeKch &&
                c.xn == xn && c.xqm == xqm &&
                c.sectionRange().let { (s, e) -> start <= e && s <= end } &&
                (weeks == null || parseWeeks(c.week).intersect(weeks).isNotEmpty())
        }

    /** week 字符串 ",12,14," -> {12, 14}（容错空段/非数字） */
    private fun parseWeeks(week: String): Set<Int> =
        week.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()

    /** 生成本地自定义课程 ID（时间戳+随机） */
    private fun localKch(): String = "local${System.currentTimeMillis()}${(1000..9999).random()}"

    /**
     * 静默校验登录态后执行云端操作：
     * 每次尝试先确保 access_token 有效（失效自动重新认证）；
     * 操作失败且为非网络错误（如 10004 未登录/风控/限流）时，强制重新登录后再试，
     * 共 [times] 次。网络错误（IOException）立即抛出，不做无谓重试。
     */
    private suspend fun <T> withLoginRetry(times: Int, block: suspend (String) -> T): T {
        var lastError: Exception? = null
        repeat(times) {
            try {
                val token = ensureAccessToken().getOrThrow()
                return block(token)
            } catch (e: Exception) {
                lastError = e
                if (e is java.io.IOException) throw e
                forceReauth().getOrElse { throw it }
            }
        }
        throw lastError ?: Exception("操作失败")
    }

    /** 添加自定义课程（本地保存 + 同步到服务端；云端失败时回滚本地插入，可重试） */
    suspend fun addCustomCourse(course: CourseEntity): SyncResult =
        addCustomCourse(course, attempts = 2)

    private suspend fun addCustomCourse(course: CourseEntity, attempts: Int): SyncResult {
        // 缺学期信息时归入当前学期（新课程总是属于当前学期）
        val cur = currentSemesterKey()
        val entity = course.copy(
            kch = if (course.kch.isEmpty()) localKch() else course.kch,
            isCustom = true,
            xn = course.xn ?: cur.first,
            xqm = course.xqm ?: cur.second,
        )
        db.courseDao().insert(entity)
        return try {
            val r = withLoginRetry(attempts) { token ->
                api.addCustomCourse(token, entity.toApiModel()).getOrThrow()
            }
            if (r.code == 1) {
                SyncResult.Success
            } else {
                Log.e("Kcb", "addCustomCourse 云端拒绝: ${r.message}")
                db.courseDao().delete(entity)
                SyncResult.Failed("云端保存失败（${r.message}），请重试")
            }
        } catch (e: Exception) {
            Log.e("Kcb", "addCustomCourse exception", e)
            db.courseDao().delete(entity)
            SyncResult.Failed(
                if (e is java.io.IOException) "无网络，请检查网络后重试"
                else "云端保存失败，请重试：${cleanMsg(e.message)}"
            )
        }
    }

    /**
     * 删除自定义课程（官方接口：POST deleZdyKc?kch=xxx，query 参数；登录态失效自动自愈重试）。
     * 本地 local* 副本可能在添加成功后、下次同步前已有云端孪生（真实雪花 kch）：
     * 直接拿 local kch 调云端必败、同步后课程"复活"。删除时先按 CourseKey 找到云端孪生，
     * 本地与云端一并删除。
     */
    suspend fun deleteCustomCourse(course: CourseEntity): SyncResult =
        deleteCustomCourse(course, attempts = 2)

    private suspend fun deleteCustomCourse(course: CourseEntity, attempts: Int): SyncResult {
        // 云端真实 kch 列表：自身（非 local 的自定义课）或全部云端孪生（local 副本）。
        // 注意排除正式课（isCustom=false 的 off_*）：同名同时段的正式课只是巧合，
        // 拿它的合成 kch 调云端删除必败且会误删本地正式课。
        val remoteKchs: List<String> = if (course.kch.startsWith("local")) {
            val key = CourseKey(course.kcmc, course.skxql, course.jc, course.xn, course.xqm)
            db.courseDao().getAll().filter {
                it.isCustom && !it.kch.startsWith("local") &&
                    CourseKey(it.kcmc, it.skxql, it.jc, it.xn, it.xqm) == key
            }.map { it.kch }
        } else listOf(course.kch)

        db.courseDao().delete(course)
        remoteKchs.forEach { db.courseDao().deleteByKch(it) }

        // 纯本地课程（从未上传成功）：本地删除即完成
        if (remoteKchs.isEmpty()) return SyncResult.Success

        return try {
            withLoginRetry(attempts) { token ->
                remoteKchs.forEach { kch ->
                    val r = api.deleteCustomCourse(token, kch).getOrThrow()
                    if (r.code != 1) throw ApiException("云端删除失败（${r.message}）")
                }
            }
            SyncResult.Success
        } catch (e: Exception) {
            Log.e("Kcb", "deleteCustomCourse exception", e)
            SyncResult.Failed(
                if (e is java.io.IOException) "无网络，课程已从本地移除但云端未删除"
                else "${cleanMsg(e.message)}，课程可能再次出现"
            )
        }
    }

    /**
     * 编辑自定义课程 = 删除旧课程（云端+本地）再重新添加（覆盖式）。
     * 删除与添加各自后台最多试 3 次（含登录态自愈重试）；
     * 目标时段已有其他自定义课则失败提示（不覆盖他人课程）。
     * 数据安全：添加失败时把原课程恢复到本地（云端已删的会在下次同步被清掉，
     * 恢复本地副本避免用户数据凭空消失）。
     */
    suspend fun updateCustomCourse(course: CourseEntity): SyncResult {
        val oldKch = course.kch
        val old = db.courseDao().getByKch(oldKch)
        if (old == null) return addCustomCourse(course.copy(kch = ""))
        val del = deleteCustomCourse(old, attempts = 3)
        if (del is SyncResult.Failed) {
            // 删除是"先本地后云端"：云端失败时本地已删，恢复本地副本避免课程凭空消失
            runCatching { db.courseDao().insert(old) }
            return SyncResult.Failed("删除原课程失败（${del.message}），未修改")
        }
        val add = addCustomCourse(course.copy(kch = ""), attempts = 3)
        if (add is SyncResult.Failed) {
            runCatching { db.courseDao().insert(old) }
            return SyncResult.Failed("${add.message}（原课程已恢复到本地）")
        }
        return add
    }

    suspend fun logout() {
        li.lyc.lzuapp.net.DebugTls.setEnabled(false)
        // 先使所有尚未提交及排队中的认证失效，再等待在途认证退出认证锁。
        authGeneration.incrementAndGet()
        withContext(NonCancellable) {
            authMutex.withLock {
                try {
                    pendingCourseSync.value = null
                    authStore.clearAccountData()
                    db.courseDao().deleteAll()
                    db.semesterDao().clear()
                } finally {
                    try {
                        li.lyc.lzuapp.net.NetAutoLogin.syncState(context, false)
                    } finally {
                        // 课程、个人数据和网络回调清理后，最后撤销驱动 UI 切换的登录态。
                        authStore.clearLoginState()
                    }
                }
            }
        }
    }

    private fun CourseEntity.toApiModel() = CourseData(
        // 本地生成的 kch 服务端无法解析（Long 类型），置空让服务端新建
        kch = if (kch.startsWith("local")) "" else kch,
        kcmc = kcmc,
        jsxm = jsxm,
        jc = jc,
        skjsl = skjsl,
        skxql = skxql.toString(),
        // 服务端要求无首尾逗号（官方 H5 为 join(",")）
        week = week.trim(','),
        bs = bs,
        xykh = xykh,
        xn = xn,
        xqm = xqm,
        status = status,
        color = color,
        skjc = skjc,
        xf = xf,
        weekFb = weekFb,
        kcrq = kcrq,
    )
}
