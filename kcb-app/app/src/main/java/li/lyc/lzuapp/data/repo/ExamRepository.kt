package li.lyc.lzuapp.data.repo

import kotlinx.coroutines.flow.Flow
import li.lyc.lzuapp.data.api.ApiException
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.model.ExamRecord
import li.lyc.lzuapp.data.db.ExamDao
import li.lyc.lzuapp.data.db.LocalExamEntity
import li.lyc.lzuapp.data.db.ScheduleExamEntity
import li.lyc.lzuapp.data.db.SemesterEntity
import java.io.IOException

/**
 * 考试安排仓库：
 * - 远端考试查询（ksap 命名空间，复用课表 access_token 链，10004 续约重试一次）
 * - 本地自添考试与本地导入课表的考试块持久化（均仅本机保存，退出账号时随 CourseRepository.logout 清除）
 */
class ExamRepository(
    private val lzuApi: LzuApi,
    private val courseRepo: CourseRepository,
    private val examDao: ExamDao,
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

    fun observeLocalExams(): Flow<List<LocalExamEntity>> = examDao.observeLocalExams()

    fun observeScheduleExams(): Flow<List<ScheduleExamEntity>> = examDao.observeScheduleExams()

    fun observeSemester(): Flow<SemesterEntity?> = courseRepo.observeSemester()

    suspend fun saveLocalExam(exam: LocalExamEntity, locationFormatter: (LocalExamEntity) -> String) {
        examDao.upsertLocalExam(exam)
        val scheduleId = "local:${exam.id}"
        val existing = examDao.getScheduleExamById(scheduleId)
        if (existing != null) {
            examDao.upsertScheduleExams(
                listOf(
                    existing.copy(
                        kcmc = exam.kcmc,
                        ksrq = exam.ksrq,
                        kskssj = exam.kskssj,
                        ksjssj = exam.ksjssj,
                        location = locationFormatter(exam),
                        kcb = exam.kcb,
                        kspcmc = exam.kspcmc,
                        ksxz = exam.ksxz,
                    ),
                ),
            )
        }
    }

    suspend fun deleteLocalExam(id: String) {
        examDao.deleteLocalExam(id)
        examDao.deleteScheduleExam("local:$id")
    }

    suspend fun importToSchedule(exams: List<ScheduleExamEntity>) {
        if (exams.isEmpty()) return
        examDao.upsertScheduleExams(exams)
    }

    suspend fun removeFromSchedule(id: String) {
        examDao.deleteScheduleExam(id)
    }

    suspend fun clearScheduleExams() {
        examDao.deleteAllScheduleExams()
    }

    /** 网关 5xx 转为可读提示，并清理可能存在的前缀错误码 */
    private fun friendlyMessage(raw: String?): String? = when {
        raw.isNullOrBlank() -> null
        raw.startsWith("HTTP 5") -> "学校考试安排服务暂不可用（服务器维护中），请稍后再试"
        else -> raw.removePrefix("bksksap: ").replace(Regex("^\\d+:\\s*"), "").ifBlank { null }
    }
}
