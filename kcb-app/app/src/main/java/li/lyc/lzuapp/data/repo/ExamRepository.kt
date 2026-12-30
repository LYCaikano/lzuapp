package li.lyc.lzuapp.data.repo

import li.lyc.lzuapp.data.api.ApiException
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.model.ExamRecord
import java.io.IOException

/**
 * 考试安排仓库（ksap 命名空间，认证复用课表 access_token 链）。
 * token 被服务端拒绝（10004）时强制续约重试一次；网络错误重试 2 次（间隔 500ms）。
 */
class ExamRepository(
    private val lzuApi: LzuApi,
    private val courseRepo: CourseRepository,
) {

    sealed interface ExamResult<out T> {
        data class Ok<T>(val data: T) : ExamResult<T>
        data class Err(val message: String) : ExamResult<Nothing>
    }

    suspend fun exams(): ExamResult<List<ExamRecord>> =
        executeWithEuspToken(courseRepo) { token ->
            lzuApi.getExamSchedule(token).getOrThrow()
        }.fold(
            onSuccess = { ExamResult.Ok(it) },
            onFailure = { e ->
                when (e) {
                    is IOException -> ExamResult.Err("无网络")
                    is ApiException -> ExamResult.Err(friendlyMessage(e.message) ?: "加载失败")
                    else -> ExamResult.Err(e.message?.ifBlank { null } ?: "登录状态失效")
                }
            },
        )

    /** 网关 5xx 转为可读提示，并清理可能存在的前缀错误码 */
    private fun friendlyMessage(raw: String?): String? = when {
        raw.isNullOrBlank() -> null
        raw.startsWith("HTTP 5") -> "学校考试安排服务暂不可用（服务器维护中），请稍后再试"
        else -> raw.removePrefix("bksksap: ").replace(Regex("^\\d+:\\s*"), "").ifBlank { null }
    }
}
