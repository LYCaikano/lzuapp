package li.lyc.lzuapp.util

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CancellationException

/**
 * 同 [runCatching]，但始终向上传播协程 [CancellationException]，
 * 防止挂起调用被取消时误转换为业务失败结果。
 */
suspend inline fun <T> runSuspendCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}

/** 轻量按钮/操作防连点冷却器（仅比较时间戳，不阻塞、不排队）。 */
class ActionCooldown(
    private val intervalMs: Long = 500L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var lastAt: Long = Long.MIN_VALUE / 2

    fun tryAcquire(): Boolean {
        val t = now()
        if (t - lastAt < intervalMs) return false
        lastAt = t
        return true
    }

    fun reset() {
        lastAt = Long.MIN_VALUE / 2
    }
}

/** 通用单构造器 [ViewModelProvider.Factory]，消除各页面重复 Factory 样板类。 */
inline fun <reified VM : ViewModel> viewModelFactory(
    crossinline creator: () -> VM,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        @Suppress("UNCHECKED_CAST")
        return creator() as T
    }
}

/** 解析课表周次串（如 ",12,14," 或 "12,14"）为正整数集合，容错空段与非数字。 */
fun parseWeekSet(week: String?): Set<Int> =
    week.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()

/** 归一化课表周次串为升序去重逗号串（如 ",14,12,12," -> "12,14"）。 */
fun normalizeWeekString(week: String?): String =
    parseWeekSet(week).sorted().joinToString(",")

/** 解析逗号分隔的非空列表（DataStore 轻量列表序列化用）。 */
fun parseCsvList(raw: String?): List<String> =
    raw.orEmpty().split(',').filter { it.isNotEmpty() }

/** 解析逗号分隔的非空集合（DataStore 轻量集合序列化用）。 */
fun parseCsvSet(raw: String?): Set<String> =
    raw.orEmpty().split(',').filterTo(mutableSetOf()) { it.isNotEmpty() }
