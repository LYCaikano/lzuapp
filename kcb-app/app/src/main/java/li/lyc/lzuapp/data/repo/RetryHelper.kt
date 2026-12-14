package li.lyc.lzuapp.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

/**
 * 仓库层通用的“会话自愈 + 网络抖动重试”执行器：
 * - 始终透传 [CancellationException]
 * - 命中 [isAuthError] 时最多触发一次 [onAuthError] 并立即重试
 * - 遇 [IOException] 且 [retryOnNetwork] 为 true 时最多重试至 [maxNetworkAttempts] 次（间隔 [networkDelayMs]）
 * - 写操作（充值下单、提交签到、提交评教、发送邮件等）必须传 [retryOnNetwork] = false 防止重复提交
 */
internal suspend fun <T> executeWithRetry(
    retryOnNetwork: Boolean = true,
    maxNetworkAttempts: Int = 3,
    networkDelayMs: Long = 500L,
    isAuthError: (Throwable) -> Boolean,
    onAuthError: suspend (Throwable) -> Unit,
    block: suspend () -> T,
): Result<T> {
    var authRetried = false
    var networkAttempts = 0
    val maxAttempts = if (retryOnNetwork) maxNetworkAttempts else 1
    while (true) {
        try {
            return Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            networkAttempts++
            if (networkAttempts < maxAttempts) {
                delay(networkDelayMs)
                continue
            }
            return Result.failure(e)
        } catch (e: Throwable) {
            if (!authRetried && isAuthError(e)) {
                authRetried = true
                try {
                    onAuthError(e)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (refreshErr: Throwable) {
                    return Result.failure(refreshErr)
                }
                continue
            }
            return Result.failure(e)
        }
    }
}
