package li.lyc.lzuapp.data.api

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import li.lyc.lzuapp.data.api.model.AccessTokenData
import li.lyc.lzuapp.data.api.model.AddCourseRequest
import li.lyc.lzuapp.data.api.model.CourseData
import li.lyc.lzuapp.data.api.model.ExamRecord
import li.lyc.lzuapp.data.api.model.GatewayResponse
import li.lyc.lzuapp.data.api.model.GradeRecord
import li.lyc.lzuapp.data.api.model.LoginData
import li.lyc.lzuapp.data.api.model.StuXqItem
import li.lyc.lzuapp.data.api.model.XlxxData
import li.lyc.lzuapp.net.newDebugTlsCall
import li.lyc.lzuapp.util.LzuCrypto
import li.lyc.lzuapp.util.runSuspendCatching
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 兰州大学课程表 API 客户端
 *
 * 认证链:
 *   loginV2 (AES) -> login_token + gateway_token
 *   getSt -> ST 票据
 *   accessTokenBySt -> access_token (120s, 仅可兑换一次)
 *   API 请求带 Authorization + Cookie: eusp_token
 */
class LzuApi(
    private val client: OkHttpClient = defaultClient(),
    private val appServiceUrl: String = APPSERVICE,
    private val serviceTimeUrl: String = SERVICE_TIME_URL,
) {

    companion object {
        const val GATEWAY = "https://gateway.lzu.edu.cn:9000"
        const val APPSERVICE = "https://appservice.lzu.edu.cn/api"
        const val SERVICE_URL = "https://gateway.lzu.edu.cn:9000/auth/token/logout"
        const val SERVICE_TIME_URL = "https://appservice.lzu.edu.cn/lzu-web-service_time_h5/"
        const val MAX_SERVICE_TIME_HTML_BYTES = 512 * 1024L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

        private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val mediaType = "application/json;charset=UTF-8".toMediaType()

    // ---------- 登录 ----------

    /**
     * 账号密码登录。可能返回 code=20001 需要短信二次认证。
     * 成功返回 LoginData；需验证码时返回的 LoginData.sessionId 非空。
     */
    suspend fun login(username: String, password: String, deviceId: String): Result<LoginData> =
        withContext(Dispatchers.IO) {
            val body = buildJsonObject {
                put("app_os", JsonPrimitive(2))
                put("name", JsonPrimitive(username))
                put("pwd", JsonPrimitive(password))
                put("device_id", JsonPrimitive(deviceId))
                put("divece_system", JsonPrimitive(Build.VERSION.RELEASE))
            }.toString()
            gatewayPost<LoginData>(
                path = "/eusp-unify-terminal/app-user/loginV2",
                body = body,
                encryptBody = true,
                decryptResp = true,
                acceptCodes = setOf(1, 20001),
            ).map { gw -> gw.data ?: LoginData() }
        }

    /** 发送短信验证码（表单，不加密） */
    suspend fun sendPhoneCaptcha(deviceId: String, sessionId: String): Result<GatewayResponse<String>> =
        withContext(Dispatchers.IO) {
            gatewayFormPost(
                "/eusp-unify-terminal/app-user/sendPhoneCaptcha",
                mapOf("deviceId" to deviceId, "sessionId" to sessionId),
            )
        }

    /** 校验短信验证码（表单，不加密） */
    suspend fun verifyPhoneCaptcha(deviceId: String, sessionId: String, captcha: String): Result<LoginData> =
        withContext(Dispatchers.IO) {
            gatewayFormPost<LoginData>(
                "/eusp-unify-terminal/app-user/verifyPhoneCaptcha",
                mapOf(
                    "deviceId" to deviceId,
                    "sessionId" to sessionId,
                    "appOs" to "1",
                    "captcha" to captcha,
                ),
            ).map { gw -> gw.data ?: LoginData() }
        }

    /**
     * 用户信息使用 **GET** 请求：loginToken 在 URL query，
     * Transfer-Encrypt: true，响应 AES 加密。POST 会被服务端拒绝（code=0）。
     * 响应 data 可能是 JSON 字符串或对象，两种格式都兼容。
     */
    suspend fun userInfo(loginToken: String, gatewayToken: String): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            gatewayGet<JsonElement>(
                path = "/eusp-unify-terminal/app-user/userInfo?loginToken=${encode(loginToken)}",
                authorization = gatewayToken,
                decryptResp = true,
            ).map { gw ->
                when (val d = gw.data) {
                    is JsonPrimitive -> json.parseToJsonElement(d.content) as? JsonObject ?: buildJsonObject {}
                    is JsonObject -> d
                    else -> buildJsonObject {}
                }
            }
        }

    private suspend fun requestSt(
        loginToken: String,
        gatewayToken: String,
        serviceId: String = "",
        service: String = "",
    ): Result<String> = withContext(Dispatchers.IO) {
        val query = "loginToken=${encode(loginToken)}&serviceId=${encode(serviceId)}&service=${encode(service)}"
        gatewayGet<String>(
            path = "/eusp-unify-terminal/app-user/getSt?$query",
            authorization = gatewayToken,
            decryptResp = true,
        ).map { it.data.orEmpty() }
    }

    /** 获取 ST 票据 */
    suspend fun getSt(loginToken: String, gatewayToken: String): Result<String> =
        requestSt(loginToken, gatewayToken)

    /** 获取指定 service 的 ST 票据（如辅导猫 iap/loginSuccess，service 需 urlencode） */
    suspend fun getSt(loginToken: String, gatewayToken: String, service: String): Result<String> =
        requestSt(loginToken, gatewayToken, service = service)

    /** 按服务目录 service_info_id 签 ST（如宿舍电费 29615） */
    suspend fun getStByServiceId(loginToken: String, gatewayToken: String, serviceId: String): Result<String> =
        requestSt(loginToken, gatewayToken, serviceId = serviceId)

    /** ST 兑换 access_token（120s 有效，仅可兑换一次） */
    suspend fun accessTokenBySt(st: String): Result<AccessTokenData> =
        withContext(Dispatchers.IO) {
            val url = "$appServiceUrl/auth/token/accessTokenBySt?st=${encode(st)}&service=${encode(SERVICE_URL)}"
            val request = Request.Builder().url(url).get().build()
            executeGateway<AccessTokenData>(request, errPrefix = "accessTokenBySt: ").map { gw ->
                gw.data ?: throw ApiException("accessTokenBySt: empty data")
            }
        }

    // ---------- 课程表 ----------

    /** 校历：当前周 / 学期信息 */
    suspend fun getXlxx(token: String): Result<XlxxData> =
        withContext(Dispatchers.IO) {
            appPost<XlxxData>("/lzu-teaching-research/kcb/getXlxx", token, body = "{}").map { it.data ?: XlxxData() }
        }

    /** 课程表数据（传空课程名返回全部课程） */
    suspend fun getCourses(token: String): Result<List<CourseData>> =
        withContext(Dispatchers.IO) {
            appPost<List<CourseData>>("/lzu-teaching-research/kcb/getKcXxByKcmc", token, body = """{"kcmc":""}""")
                .map { it.data.orEmpty() }
        }

    /** 添加/更新自定义课程 */
    suspend fun addCustomCourse(token: String, course: CourseData): Result<GatewayResponse<JsonElement>> =
        withContext(Dispatchers.IO) {
            appPost(
                "/lzu-teaching-research/kcb/addorUpdateZdyKc",
                token,
                body = json.encodeToString(AddCourseRequest(listOf(course))),
            )
        }

    /** 删除自定义课程（官方 H5：POST deleZdyKc?kch=xxx，kch 走 URL query 参数） */
    suspend fun deleteCustomCourse(token: String, kch: String): Result<GatewayResponse<JsonElement>> =
        withContext(Dispatchers.IO) {
            appPost(
                "/lzu-teaching-research/kcb/deleZdyKc?kch=${encode(kch)}",
                token,
                body = "{}",
            )
        }

    /**
     * 按周取课：GET getZdyCourse?zc=周次&qsbz=起始日。
     * 该 GET 不能带 Content-Type 头，否则服务端返回 {"code":0,"失败"}。
     * 返回该周有课的课程条目（含正式课；kcrq 为该周具体上课日期，week 为完整周次模式）。
     */
    suspend fun getWeekCourses(token: String, zc: Int, qsbz: Int = 0): Result<List<CourseData>> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("$appServiceUrl/lzu-teaching-research/kcb/getZdyCourse?zc=$zc&qsbz=$qsbz")
                .get()
                .header("Authorization", token)
                .header("Cookie", "eusp_token=$token")
                .build()
            executeGateway<List<CourseData>>(request, errPrefix = "getZdyCourse zc=$zc: ")
                .map { it.data.orEmpty() }
        }

    // ---------- 成绩查询（wdcj 命名空间，认证同课表） ----------

    /** 有成绩的学期列表。注意此处 xqm 语义与课表不同：1=秋季 2=春季 */
    suspend fun getStuXqList(token: String): Result<List<StuXqItem>> =
        withContext(Dispatchers.IO) {
            appPost<List<StuXqItem>>("/lzu-teaching-research/wdcj/getStuXq", token, body = "{}")
                .map { it.data.orEmpty() }
        }

    /**
     * 成绩列表。xn/xqm 传 0 = 全部学期。
     * 响应 message 是总条数；data 以页码字符串为 key（{"1":[...]}），全部合并返回。
     */
    suspend fun getGrades(token: String, xn: Int = 0, xqm: Int = 0): Result<List<GradeRecord>> =
        withContext(Dispatchers.IO) {
            val body = """{"page":1,"size":999,"xn":$xn,"xqm":$xqm}"""
            appPost<Map<String, List<GradeRecord>>>(
                "/lzu-teaching-research/wdcj/getWdcj", token, body = body,
            ).map { gw -> gw.data.orEmpty().values.flatten() }
        }

    // ---------- 考试安排（ksap 命名空间，认证同课表/成绩） ----------

    /**
     * 考试安排：GET /lzu-teaching-research/ksap/bksksap（无 Content-Type 头，与官方 H5/PC 一致）。
     * errPrefix 留空以保持 10004 错误码在 message 开头，供 executeWithEuspToken 识别并续约。
     */
    suspend fun getExamSchedule(token: String): Result<List<ExamRecord>> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("$appServiceUrl/lzu-teaching-research/ksap/bksksap")
                .get()
                .header("Authorization", token)
                .header("Cookie", "eusp_token=$token")
                .build()
            executeGateway<List<ExamRecord>>(request).map { it.data.orEmpty() }
        }

    // ---------- 服务时间（公开静态 HTML，无需登录） ----------

    /** 拉取服务时间 H5 页面 HTML 及 Last-Modified 头（限制最大 512KB 防异常响应撑爆内存） */
    suspend fun getServiceTimeHtml(): Result<ServiceTimePageRaw> =
        withContext(Dispatchers.IO) {
            runSuspendCatching {
                val request = Request.Builder()
                    .url(serviceTimeUrl)
                    .get()
                    .build()
                client.newDebugTlsCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw ApiException("HTTP ${resp.code}")
                    val body = resp.body ?: throw ApiException("服务时间页面为空")
                    if (body.contentLength() > MAX_SERVICE_TIME_HTML_BYTES) {
                        throw ApiException("服务时间页面体积超出限制")
                    }
                    val source = body.source()
                    if (source.request(MAX_SERVICE_TIME_HTML_BYTES + 1)) {
                        throw ApiException("服务时间页面体积超出限制")
                    }
                    val bytes = source.readByteArray()
                    if (bytes.size > MAX_SERVICE_TIME_HTML_BYTES) {
                        throw ApiException("服务时间页面体积超出限制")
                    }
                    ServiceTimePageRaw(
                        html = bytes.toString(Charsets.UTF_8),
                        lastModified = resp.header("Last-Modified")?.trim()?.ifBlank { null },
                    )
                }
            }
        }

    /**
     * 邮箱跳转（appMail 卡片）：返回 Coremail 手机端带 sid 的完整 URL。
     * 注意：响应是裸字符串（非 GatewayResponse JSON），sid 短时效，拿到即用。
     */
    suspend fun getMailJumpUrl(token: String): Result<String> =
        withContext(Dispatchers.IO) {
            runSuspendCatching {
                val request = Request.Builder()
                    .url("$appServiceUrl/eusp-email-server/service/mail/getJumpMenu")
                    .post("""{"data":{}}""".toRequestBody(mediaType))
                    .header("Authorization", token)
                    .header("Cookie", "eusp_token=$token")
                    .build()
                client.newDebugTlsCall(request).execute().use { resp ->
                    val text = resp.body?.string().orEmpty().trim()
                    if (!resp.isSuccessful) throw ApiException("HTTP ${resp.code}: $text")
                    // 成功是裸 URL 字符串；失败是 GatewayResponse JSON（code 前置给上层重试判定）
                    if (text.startsWith("http")) return@use text
                    val gw = runCatching {
                        json.decodeFromString<GatewayResponse<JsonElement>>(text)
                    }.getOrNull()
                    if (gw != null) throw ApiException("${gw.code}: ${gw.message}")
                    throw ApiException("getJumpMenu: $text")
                }
            }
        }

    // ---------- HTTP 封装 ----------

    private suspend inline fun <reified T> executeGateway(
        request: Request,
        decryptResp: Boolean = false,
        acceptCodes: Set<Int> = setOf(1),
        errPrefix: String = "",
    ): Result<GatewayResponse<T>> = runSuspendCatching {
        client.newDebugTlsCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw ApiException("HTTP ${resp.code}: $text")
            val final = if (decryptResp) LzuCrypto.decryptHex(text) else text
            val gw = json.decodeFromString<GatewayResponse<T>>(final)
            if (gw.code !in acceptCodes) {
                throw ApiException("$errPrefix${gw.code}: ${gw.message}")
            }
            gw
        }
    }

    /** gateway 网关 POST。AES 加密/解密，[acceptCodes] 之外的 code 视为异常。 */
    private suspend inline fun <reified T> gatewayPost(
        path: String,
        body: String,
        encryptBody: Boolean = false,
        decryptResp: Boolean = false,
        authorization: String = "",
        acceptCodes: Set<Int> = setOf(1),
    ): Result<GatewayResponse<T>> {
        val finalBody = if (encryptBody) LzuCrypto.encryptToHex(body) else body
        val request = Request.Builder()
            .url(GATEWAY + path)
            .post(finalBody.toRequestBody(mediaType))
            .apply {
                if (encryptBody) header("Transfer-Encrypt", "true")
                if (authorization.isNotEmpty()) header("Authorization", authorization)
            }
            .build()
        return executeGateway(request, decryptResp = decryptResp, acceptCodes = acceptCodes)
    }

    private suspend inline fun <reified T> gatewayGet(
        path: String,
        authorization: String = "",
        decryptResp: Boolean = false,
    ): Result<GatewayResponse<T>> {
        val request = Request.Builder()
            .url(GATEWAY + path)
            .get()
            .apply {
                if (authorization.isNotEmpty()) header("Authorization", authorization)
                if (decryptResp) header("Transfer-Encrypt", "true")
            }
            .build()
        return executeGateway(request, decryptResp = decryptResp)
    }

    private suspend inline fun <reified T> gatewayFormPost(
        path: String,
        params: Map<String, String>,
    ): Result<GatewayResponse<T>> {
        val form = FormBody.Builder().apply {
            params.forEach { (k, v) -> add(k, v) }
        }.build()
        val request = Request.Builder()
            .url(GATEWAY + path)
            .post(form)
            .build()
        return executeGateway(request)
    }

    private suspend inline fun <reified T> appPost(
        path: String,
        token: String,
        body: String,
    ): Result<GatewayResponse<T>> {
        val request = Request.Builder()
            .url(appServiceUrl + path)
            .post(body.toRequestBody(mediaType))
            .header("Authorization", token)
            .header("Cookie", "eusp_token=$token")
            .build()
        return executeGateway(request)
    }
}

data class ServiceTimePageRaw(
    val html: String,
    val lastModified: String? = null,
)

class ApiException(message: String) : Exception(message)
