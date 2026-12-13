package li.lyc.lzuapp.data.repo

import li.lyc.lzuapp.data.api.ApiException
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.model.GradeRecord
import li.lyc.lzuapp.data.api.model.StuXqItem
import java.io.IOException

/**
 * 成绩查询仓库（wdcj 接口，认证复用课表 access_token 链）。
 * token 被服务端拒绝（10004）时强制续约重试一次；网络错误重试 2 次（间隔 500ms）。
 */
class GradeRepository(
    private val lzuApi: LzuApi,
    private val courseRepo: CourseRepository,
) {

    sealed interface GradeResult<out T> {
        data class Ok<T>(val data: T) : GradeResult<T>
        data class Err(val message: String) : GradeResult<Nothing>
    }

    private suspend fun <T> withToken(block: suspend (String) -> T): GradeResult<T> {
        var forcedToken: String? = null
        return executeWithRetry(
            retryOnNetwork = true,
            isAuthError = { it is ApiException && it.message?.startsWith("10004") == true },
            onAuthError = {
                forcedToken = courseRepo.forceAccessToken().getOrThrow()
            },
        ) {
            val token = forcedToken?.also { forcedToken = null }
                ?: courseRepo.validAccessToken().getOrThrow()
            block(token)
        }.fold(
            onSuccess = { GradeResult.Ok(it) },
            onFailure = { e ->
                when (e) {
                    is IOException -> GradeResult.Err("无网络")
                    is ApiException -> GradeResult.Err(friendlyMessage(e.message) ?: "加载失败")
                    else -> GradeResult.Err(e.message?.ifBlank { null } ?: "登录状态失效")
                }
            },
        )
    }

    /** 网关 5xx（后端挂起/维护，如 wdcj 504 Gateway Timeout）转为可读提示 */
    private fun friendlyMessage(raw: String?): String? = when {
        raw == null -> null
        raw.startsWith("HTTP 5") -> "学校成绩服务暂不可用（服务器维护中），请稍后再试"
        else -> raw
    }

    /** 有成绩的学期列表 */
    suspend fun semesters(): GradeResult<List<StuXqItem>> = withToken { lzuApi.getStuXqList(it).getOrThrow() }

    /** 成绩列表（xn/xqm 传 0 = 全部学期） */
    suspend fun grades(xn: Int = 0, xqm: Int = 0): GradeResult<List<GradeRecord>> =
        withToken { lzuApi.getGrades(it, xn, xqm).getOrThrow() }
}
