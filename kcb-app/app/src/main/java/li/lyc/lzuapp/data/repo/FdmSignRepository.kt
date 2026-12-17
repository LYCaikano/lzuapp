package li.lyc.lzuapp.data.repo

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import li.lyc.lzuapp.data.AuthStore
import li.lyc.lzuapp.data.api.FdmApi
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.util.intOrZero
import li.lyc.lzuapp.util.runSuspendCatching
import li.lyc.lzuapp.util.str
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** 日常签到某天的任务列表（本月记录） */
data class FdmSignDayTasks(val dayInMonth: String, val tasks: List<FdmSignTask>)

/** 日常签到任务（wec-counselor-sign-apps） */
data class FdmSignTask(
    val category: FdmCategory,
    val stuSignWid: String,
    val signInstanceWid: String,
    val signWid: String,
    val taskName: String,
    val senderUserName: String,
    /** 完整签到时段（"yyyy-MM-dd HH:mm"）；解析失败为空串 */
    val beginTime: String,
    val endTime: String,
    val rateSignDate: String,
    val taskType: String,
    val signStatus: String,
    val isMalposition: String,
    val isLate: Boolean,
) {
    /** 当前是否在签到时段内；缺少时间字段时放行（由服务端最终校验） */
    val inSignWindow: Boolean
        get() {
            if (beginTime.isBlank() || endTime.isBlank()) return true
            val b = runCatching { signTaskTimeFormat.get()!!.parse(beginTime)?.time }.getOrNull() ?: return true
            val e = runCatching { signTaskTimeFormat.get()!!.parse(endTime)?.time }.getOrNull() ?: return true
            return System.currentTimeMillis() in b..e
        }

    /** 时段显示（"21:00-22:00"） */
    val timeRange: String
        get() = if (beginTime.isBlank() || endTime.isBlank()) {
            "以任务说明为准"
        } else {
            "${beginTime.substringAfter(" ")}-${endTime.substringAfter(" ")}"
        }

    val signableNow: Boolean
        get() = (category == FdmCategory.UNSIGNED || category == FdmCategory.REGISTER_LEAVE) &&
            inSignWindow
}

private val signTaskTimeFormat = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
}

/** 附加填写项的一个选项 */
data class FdmExtraFieldItem(
    val wid: String,
    val content: String,
    val isOther: Boolean,
    val isAbnormal: Boolean,
)

/** 附加填写项（单选） */
data class FdmExtraField(
    val wid: String,
    val title: String,
    val description: String,
    val hasOtherItems: Boolean,
    val items: List<FdmExtraFieldItem>,
)

/** 日常签到任务详情 */
data class FdmSignDetail(
    val signMode: Int,
    val isPhoto: Boolean,
    val photoTip: String,
    val fences: List<FdmFence>,
    val allowOutOfFence: Boolean,
    val signInstanceWid: String,
    val taskName: String,
    val senderUserName: String,
    val beginTime: String,
    val endTime: String,
    val signPhotoUrl: String?,
    val signAddress: String?,
    val signTime: String?,
    val signLng: Double?,
    val signLat: Double?,
    val allowUpdate: Boolean,
    val updateLimit: Int?,
    val updateLeftNum: Int?,
    val isNeedExtra: Boolean,
    val extraFields: List<FdmExtraField>,
) {
    /** 本端不支持的签到模式提示；null = 支持（定位/拍照签到） */
    val unsupportedHint: String?
        get() = when (signMode) {
            1, 2, 4 -> "该任务需扫码签到，请到企业微信完成"
            3 -> "该任务需 IoT 设备签到，请到企业微信完成"
            5 -> "该任务需 NFC 签到，请到企业微信完成"
            else -> null
        }

    val canUpdate: Boolean
        get() = allowUpdate && (updateLimit == null || updateLimit <= 0 || (updateLeftNum ?: 1) > 0)
}

/**
 * 辅导猫日常签到仓库：与查寝同一套 CAS 认证链，但使用独立的 sign-apps Cookie 罐与接口前缀。
 * 读操作网络错误重试 2 次，写操作（提交签到）不重试防重复提交。
 */
class FdmSignRepository(
    private val authStore: AuthStore,
    private val lzuApi: LzuApi,
    private val fdmApi: FdmApi,
    private val courseRepo: CourseRepository,
) {

    sealed interface FdmResult<out T> {
        data class Ok<T>(val data: T) : FdmResult<T>
        data class Err(val message: String, val reason: SyncFailReason = SyncFailReason.OTHER) : FdmResult<Nothing>
    }

    private val sessionMutex = Mutex()

    fun log(msg: String) = fdmApi.logRepo(msg)

    private suspend fun ensureFdmSession(): Result<Unit> = sessionMutex.withLock { ensureSessionLocked() }

    private suspend fun ensureSessionLocked(): Result<Unit> {
        if (fdmApi.hasSession()) {
            log("sign ensureSession: 内存会话在，直接用")
            return Result.success(Unit)
        }
        log("sign ensureSession: 无内存会话，跑认证链")
        val first = loginLocked()
        if (first.isSuccess) {
            log("sign ensureSession: 认证链成功")
            return first
        }
        log("sign ensureSession: 认证链失败(${first.exceptionOrNull()?.message})，尝试静默重登录")
        if (first.exceptionOrNull() is IOException) return first
        val s = authStore.current()
        val relogin = courseRepo.login(s.username, s.password, expectedSession = s)
        if (relogin !is LoginResult.Success) {
            return Result.failure(
                if (relogin is LoginResult.Failed && relogin.reason == SyncFailReason.NETWORK)
                    IOException("无网络")
                else Exception("登录状态失效")
            )
        }
        return loginLocked()
    }

    private suspend fun clearSession() = sessionMutex.withLock { fdmApi.clearSession() }

    suspend fun logout() = clearSession()

    private suspend fun loginLocked(): Result<Unit> {
        val cur = authStore.current()
        if (!cur.isLoggedIn) return Result.failure(Exception("未登录"))
        return runSuspendCatching { fdmApi.fdmLogin(cur.loginToken, cur.gatewayToken, lzuApi) }
    }

    private suspend fun <T> withFdmRetry(
        retryOnNetwork: Boolean = true,
        block: suspend () -> T,
    ): FdmResult<T> = executeWithRetry(
        retryOnNetwork = retryOnNetwork,
        isAuthError = { e ->
            if (e is FdmApi.FdmException) {
                Log.w("FdmSignRepo", "api err auth=${e.isAuth} msg=${e.message}")
                e.isAuth
            } else false
        },
        onAuthError = { clearSession() },
    ) {
        ensureFdmSession().getOrThrow()
        block()
    }.fold(
        onSuccess = { FdmResult.Ok(it) },
        onFailure = { e ->
            if (e is IOException) FdmResult.Err("无网络", SyncFailReason.NETWORK)
            else FdmResult.Err(e.message ?: "操作失败")
        },
    )

    /** 登录态真实校验：调用今日任务接口确认会话有效（失效自动重跑认证链） */
    suspend fun checkLoginState(): FdmResult<Unit> = withFdmRetry { fdmApi.dailySignTasks() }

    suspend fun forceRelogin(): FdmResult<Unit> {
        var lastErr: Throwable? = null
        repeat(2) { attempt ->
            val r = sessionMutex.withLock {
                fdmApi.clearSession()
                ensureSessionLocked()
            }
            if (r.isSuccess) return FdmResult.Ok(Unit)
            val e = r.exceptionOrNull()
            if (e is CancellationException) throw e
            if (e is IOException && attempt == 0) {
                delay(500)
                return@repeat
            }
            lastErr = e
        }
        return FdmResult.Err(
            lastErr?.message ?: "登录状态失效",
            if (lastErr is IOException) SyncFailReason.NETWORK else SyncFailReason.LOGIN,
        )
    }

    /** 今日日常签到任务 */
    suspend fun dailyTasks(): FdmResult<List<FdmSignTask>> = withFdmRetry {
        parseTasks(fdmApi.dailySignTasks())
    }

    /** 本月按天任务记录（含今日已签到任务，用于兜底今日任务接口为空的情况） */
    suspend fun monthData(month: String): FdmResult<List<FdmSignDayTasks>> = withFdmRetry {
        val rows = (fdmApi.dailySignMonthTasks(month)["rows"] as? JsonArray).orEmpty()
        rows.mapNotNull { el ->
            (el as? JsonObject)?.let { row ->
                FdmSignDayTasks(row.str("dayInMonth"), parseTasks(row))
            }
        }
    }

    /** 任务详情（围栏/拍照要求/附加填写项） */
    suspend fun taskDetail(task: FdmSignTask): FdmResult<FdmSignDetail> = withFdmRetry {
        fdmApi.dailySignDetail(task.signInstanceWid, task.signWid).toDetail()
    }

    /**
     * 提交签到（写操作，网络错误不重试）：
     * 有照片先 OSS 直传 -> submitSign；额外字段任务必须提供 extraItems。
     */
    suspend fun sign(
        detail: FdmSignDetail,
        longitude: Double,
        latitude: Double,
        isMalposition: Boolean,
        reason: String,
        photo: ByteArray?,
        extraItems: List<Pair<String, String>>,
    ): FdmResult<Unit> = withFdmRetry(retryOnNetwork = false) {
        if (fdmApi.dailySignCheckValidation()) {
            throw FdmApi.FdmException("触发风控验证，请到企业微信完成本次签到")
        }
        val photoUrl = if (photo != null) fdmApi.uploadDailySignPhoto(photo) else ""
        fdmApi.submitDailySign(
            signInstanceWid = detail.signInstanceWid,
            longitude = longitude,
            latitude = latitude,
            isMalposition = if (isMalposition) 1 else 0,
            abnormalReason = if (isMalposition) reason else "",
            signPhotoUrl = photoUrl,
            position = FdmRepository.nearestFence(detail.fences, longitude, latitude)?.address.orEmpty(),
            isNeedExtra = detail.isNeedExtra,
            extraItems = extraItems,
        )
    }

    // ---------- 解析 ----------

    private fun parseTasks(obj: JsonObject): List<FdmSignTask> {
        val out = mutableListOf<FdmSignTask>()
        fun add(key: String, cat: FdmCategory) {
            (obj[key] as? JsonArray)?.forEach { el ->
                (el as? JsonObject)?.let { out.add(it.toTask(cat)) }
            }
        }
        add("signedTasks", FdmCategory.SIGNED)
        add("unSignedTasks", FdmCategory.UNSIGNED)
        add("leaveTasks", FdmCategory.LEAVE)
        add("registerLeaveTasks", FdmCategory.REGISTER_LEAVE)
        return out
    }

    private fun JsonObject.toTask(cat: FdmCategory): FdmSignTask {
        val (begin, end) = parseWindow(this)
        return FdmSignTask(
            category = cat,
            stuSignWid = str("stuSignWid"),
            signInstanceWid = str("signInstanceWid"),
            signWid = str("signWid"),
            taskName = str("taskName"),
            senderUserName = str("senderUserName"),
            beginTime = begin,
            endTime = end,
            rateSignDate = str("rateSignDate"),
            taskType = str("taskType"),
            signStatus = str("signStatus"),
            isMalposition = str("isMalposition"),
            isLate = str("late") == "1",
        )
    }

    /**
     * 解析签到时段：
     * 优先 singleTaskBeginTime/EndTime；否则由 rateSignDate + rateTaskBeginTime/EndTime 拼出
     * （循环签到通常只有时分，日期取自 rateSignDate，跨午夜则结束时间加一天）。
     */
    private fun parseWindow(obj: JsonObject): Pair<String, String> {
        val sb = obj.str("singleTaskBeginTime").trim()
        val se = obj.str("singleTaskEndTime").trim()
        if (sb.contains(":") && se.contains(":") && sb.contains("-") && se.contains("-")) {
            return normalizeDateTime(sb) to normalizeDateTime(se)
        }
        val rb = obj.str("rateTaskBeginTime").trim().take(5)
        val re = obj.str("rateTaskEndTime").trim().take(5)
        if (rb.length < 4 || re.length < 4) return "" to ""
        val dateText = obj.str("rateSignDate")
        val m = Regex("""(\d{4})\D+(\d{1,2})\D+(\d{1,2})""").find(dateText)
        val date = if (m != null) {
            "%04d-%02d-%02d".format(
                m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(),
            )
        } else {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
        }
        val begin = normalizeDateTime("$date $rb")
        var end = normalizeDateTime("$date $re")
        if (end.isNotBlank() && begin.isNotBlank() && end <= begin) {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            runCatching {
                val cal = Calendar.getInstance()
                cal.time = fmt.parse(end)!!
                cal.add(Calendar.DAY_OF_MONTH, 1)
                end = fmt.format(cal.time)
            }
        }
        return begin to end
    }

    private fun normalizeDateTime(raw: String): String {
        val input = raw.trim()
        val patterns = listOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd HH:mm:ss", "yyyy-M-d H:mm")
        patterns.forEach { p ->
            val fmt = SimpleDateFormat(p, Locale.US).apply { isLenient = false }
            val d = runCatching { fmt.parse(input) }.getOrNull()
            if (d != null) return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(d)
        }
        return ""
    }

    private fun JsonObject.toDetail(): FdmSignDetail {
        val fences = (this["signPlaceSelected"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonObject)?.let { p ->
                val lng = p.str("longitude").toDoubleOrNull()
                val lat = p.str("latitude").toDoubleOrNull()
                if (lng == null || lat == null) null
                else FdmFence(
                    address = p.str("address"),
                    longitude = lng,
                    latitude = lat,
                    radius = p.str("radius").toDoubleOrNull() ?: 0.0,
                )
            }
        }.orEmpty()
        val photoTip = (this["photograph"] as? JsonArray)?.firstOrNull()
            ?.let { (it as? JsonObject)?.str("content") }.orEmpty()
        val extraFields = (this["extraField"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonObject)?.let { f ->
                val items = (f["extraFieldItems"] as? JsonArray)?.mapNotNull { itemEl ->
                    (itemEl as? JsonObject)?.let { item ->
                        FdmExtraFieldItem(
                            wid = item.str("wid"),
                            content = item.str("content"),
                            isOther = item.str("isOtherItems") == "1" ||
                                item.str("isOtherItems").equals("true", ignoreCase = true),
                            isAbnormal = item.str("isAbnormal") == "1" ||
                                item.str("isAbnormal").equals("true", ignoreCase = true),
                        )
                    }
                }.orEmpty()
                FdmExtraField(
                    wid = f.str("wid").ifBlank { f.str("title") },
                    title = f.str("title"),
                    description = f.str("description"),
                    hasOtherItems = intOrZero("hasOtherItems") == 1 || items.any { it.isOther },
                    items = items,
                )
            }
        }.orEmpty()
        val (begin, end) = parseWindow(this)
        return FdmSignDetail(
            signMode = intOrZero("signMode"),
            isPhoto = intOrZero("isPhoto") == 1,
            photoTip = photoTip,
            fences = fences,
            allowOutOfFence = intOrZero("signCondition") == 1,
            signInstanceWid = str("signInstanceWid"),
            taskName = str("taskName"),
            senderUserName = str("senderUserName"),
            beginTime = begin,
            endTime = end,
            signPhotoUrl = str("signPhotoUrl").ifBlank { null },
            signAddress = str("signAddress").ifBlank { null },
            signTime = str("signTime").ifBlank { null },
            signLng = str("longitude").toDoubleOrNull(),
            signLat = str("latitude").toDoubleOrNull(),
            allowUpdate = (this["isAllowUpdate"] as? JsonPrimitive)?.let {
                it.content != "0" && !it.content.equals("false", true)
            } ?: true,
            updateLimit = (this["updateLimit"] as? JsonPrimitive)?.intOrNull,
            updateLeftNum = (this["leftNum"] as? JsonPrimitive)?.intOrNull,
            isNeedExtra = intOrZero("isNeedExtra") == 1 || extraFields.isNotEmpty(),
            extraFields = extraFields,
        )
    }
}
