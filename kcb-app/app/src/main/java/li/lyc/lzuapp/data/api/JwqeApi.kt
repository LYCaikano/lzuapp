package li.lyc.lzuapp.data.api

import li.lyc.lzuapp.net.newDebugTlsCall

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import li.lyc.lzuapp.data.api.model.EvalAnswer
import li.lyc.lzuapp.data.api.model.EvalCourse
import li.lyc.lzuapp.data.api.model.EvalQuestion
import li.lyc.lzuapp.data.api.model.EvalSubmitItem
import li.lyc.lzuapp.data.api.model.EvalTask
import li.lyc.lzuapp.data.api.model.EvalTeacherQuery
import li.lyc.lzuapp.data.api.model.EvalTeacherRecord
import li.lyc.lzuapp.data.api.model.JwqeLoginData
import li.lyc.lzuapp.data.api.model.JwqePage
import li.lyc.lzuapp.data.api.model.JwqeRecordPage
import li.lyc.lzuapp.data.api.model.JwqeResponse
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 学生评教 API 客户端。
 *
 * 接口：https://jwqe.lzu.edu.cn:8080/api，全部 POST。
 * 认证：doLogin 用 CAS ST 换 accessToken（此请求不带 Authorization）；
 *       之后业务请求带 `Authorization: Bearer <accessToken>`。
 * 响应：读接口兼容 code==200/0，保存接口只接受 code==200；
 *       HTTP 401、或 message 含「授权失效」「已在其他地方登录」= 鉴权失效（可重新 doLogin 自愈）。
 * 教师查询使用 JSON object，提交使用 JSON 数组，两者 URL 末尾均追加 ?a=1。
 */
class JwqeApi(
    private val client: OkHttpClient = defaultClient(),
    private val gate: EvalRequestGate = EvalRequestGate(),
    private val baseUrl: String = BASE,
) {

    companion object {
        const val BASE = "https://jwqe.lzu.edu.cn:8080/api"

        fun defaultClient(base: OkHttpClient = OkHttpClient()): OkHttpClient = base.newBuilder()
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

        /** 鉴权失效文案（授权失效/异地登录被挤） */
        private fun isAuthMsg(msg: String): Boolean =
            msg.contains("授权失效") || msg.contains("已在其他地方登录")
    }

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
    }
    private val jsonMedia = "application/json".toMediaType()

    /** 评教业务异常；[isAuth] = 授权失效/被挤（可重新 doLogin 自愈一次） */
    class JwqeException(message: String, val isAuth: Boolean = false) : Exception(message)

    // ---------- 登录 ----------

    /** CAS ST 登录换 accessToken（UUID）；成功判定 code==200 && message==""，token 为空视为失败 */
    suspend fun doLogin(st: String): String = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("userToken", st)
            .add("clientid", "")
            .add("dataType", "foreEnd")
            .add("type", "mobile")
            .build()
        val r = decode<JwqeResponse<JwqeLoginData>>(execute("/manage/cas/doLogin", form, token = null))
        val token = r.data?.accessToken.orEmpty()
        if ((r.code == 200 || r.code == 0) && token.isNotEmpty()) return@withContext token
        throw JwqeException(r.message.ifBlank { "评教登录失败" }, isAuthMsg(r.message))
    }

    // ---------- 业务接口 ----------

    /** 评教任务列表 */
    suspend fun getTasks(token: String): List<EvalTask> = withContext(Dispatchers.IO) {
        pagePost("/xspj/xspj/getXspjtask", emptyMap(), token)
    }

    /** 普通任务下的评教课程 */
    suspend fun getCourses(token: String, taskid: String): List<EvalCourse> = withContext(Dispatchers.IO) {
        pagePost("/xspj/xspj/getXspjStudentCourses", mapOf("taskid" to taskid), token)
    }

    /** 根据合讲教师数评价任务下的课程 */
    suspend fun getStudentEvaluation(token: String, taskid: String): List<EvalCourse> =
        withContext(Dispatchers.IO) {
            pagePost("/xspj/xspj/getStudentEvaluation", mapOf("taskid" to taskid), token)
        }

    /** 指标体系题目（indexid 原样传任务的逗号串即可，服务端按 pjcoursetype 匹配） */
    suspend fun getQuestions(token: String, indexid: String, pjcoursetype: String): List<EvalQuestion> =
        withContext(Dispatchers.IO) {
            pagePost(
                "/xspj/xspj/getXspjTindexSystem",
                mapOf("indexid" to indexid, "pjcoursetype" to pjcoursetype), token,
            )
        }

    /** 已提交答案（回填已评/暂存），pjjgid 来自课程或教师条目 */
    suspend fun getAnswers(token: String, pjjgid: Long): List<EvalAnswer> = withContext(Dispatchers.IO) {
        pagePost("/xspj/xspj/getevaluateResultId", mapOf("id" to pjjgid.toString()), token)
    }

    /** 合讲教师列表，解析 data.pageData.records */
    suspend fun getJobnumberEvaluation(token: String, query: EvalTeacherQuery): List<EvalTeacherRecord> =
        withContext(Dispatchers.IO) {
            val body = json.encodeToString(query).toRequestBody(jsonMedia)
            val r = decode<JwqeResponse<JwqeRecordPage<EvalTeacherRecord>>>(
                execute("/xspj/xspj/getJobnumberEvaluation?a=1", body, token)
            )
            if (r.code != 200 && r.code != 0) {
                throw JwqeException(r.message.ifBlank { "操作失败" }, isAuthMsg(r.message))
            }
            r.data?.pageData?.records.orEmpty()
        }

    /** 按普通课程、合讲课程或合讲教师选择保存路径；成功只接受业务 code==200 */
    suspend fun submit(token: String, items: List<EvalSubmitItem>, pjtype: String, beforeSend: (() -> Unit)? = null) =
        withContext(Dispatchers.IO) {
            val path = when (pjtype) {
                "hjjskc" -> "/xspj/xspj/saveStudentEvaluationComment?a=1"
                "hjjspj" -> "/xspj/xspj/saveStudentSpeakComment?a=1"
                else -> "/xspj/xspj/saveStudentComment?a=1"
            }
            val body = json.encodeToString(items).toRequestBody(jsonMedia)
            val r = decode<JwqeResponse<JsonElement>>(execute(path, body, token, beforeSend))
            if (r.code != 200) {
                throw JwqeException(r.message.ifBlank { "提交失败" }, isAuthMsg(r.message))
            }
        }

    // ---------- HTTP 封装 ----------

    /** form-urlencoded POST 并取出 data.pageData 列表；业务失败抛 [JwqeException] */
    private suspend inline fun <reified T> pagePost(path: String, params: Map<String, String>, token: String): List<T> {
        val form = FormBody.Builder().apply { params.forEach { (k, v) -> add(k, v) } }.build()
        val r = decode<JwqeResponse<JwqePage<T>>>(execute(path, form, token))
        if (r.code != 200 && r.code != 0) {
            throw JwqeException(r.message.ifBlank { "操作失败" }, isAuthMsg(r.message))
        }
        return r.data?.pageData.orEmpty()
    }

    /** 实际执行请求；HTTP 401 按鉴权失效抛出 */
    private suspend fun execute(path: String, body: RequestBody, token: String?, beforeSend: (() -> Unit)? = null): String =
        gate.request(write = path.contains("/save")) {
            val request = Request.Builder().url(baseUrl + path).post(body).apply {
                if (!token.isNullOrEmpty()) header("Authorization", "Bearer $token")
            }.build()
            val transport = if (beforeSend == null) client else client.newBuilder()
                .addNetworkInterceptor { chain ->
                    // Runs after gate/auth/DNS/connect/TLS, immediately before HTTP request headers.
                    beforeSend()
                    chain.proceed(chain.request())
                }.build()
            transport.newDebugTlsCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val envelope = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                val businessCode = envelope?.get("code")?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }
                val messages = listOf("message", "msg", "error", "error_description").mapNotNull { name ->
                    envelope?.get(name)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                }.joinToString(" ")
                // Inspect status fields, not arbitrary data (which can contain user evaluation text).
                val frequent = listOf("操作频繁", "请求频繁", "访问频繁", "请稍后再试", "请稍后重试", "请求过于频繁", "操作过于频繁", "访问过于频繁", "系统繁忙", "服务繁忙", "too many requests", "rate limit", "too frequent", "try again later")
                    .any { messages.contains(it, ignoreCase = true) } ||
                    (envelope == null && listOf("操作频繁", "请求频繁", "请稍后再试", "too many requests").any { text.contains(it, ignoreCase = true) })
                val limitCode = if (resp.code == 429 || resp.code == 403 || resp.code == 503) resp.code else businessCode
                if (limitCode == 429 || limitCode == 403 || limitCode == 503 || frequent) {
                    val now = System.currentTimeMillis()
                    val retry = resp.header("Retry-After")
                    val seconds = retry?.toLongOrNull()?.coerceAtLeast(0)
                    val date = retry?.let {
                        runCatching { java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
                    }
                    val minimum = now + if (limitCode == 403) 300_000 else 60_000
                    throw EvalRateLimitedException(maxOf(minimum, seconds?.let { if (it > (Long.MAX_VALUE - now) / 1000) Long.MAX_VALUE else now + it * 1000 } ?: date ?: 0))
                }
                if (resp.code == 401) throw JwqeException("授权失效", isAuth = true)
                if (!resp.isSuccessful) throw JwqeException("HTTP ${resp.code}")
                text
            }
        }

    /** 解析响应；不可解析（HTML 错误页等）统一转业务异常，不把解析栈/乱码抛给上层 */
    private inline fun <reified T> decode(text: String): T =
        try {
            json.decodeFromString<T>(text)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw JwqeException("服务异常")
        }
}
