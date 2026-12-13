package li.lyc.lzuapp.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import li.lyc.lzuapp.data.api.ApiException
import li.lyc.lzuapp.data.api.CoremailApi
import li.lyc.lzuapp.data.api.LzuApi
import li.lyc.lzuapp.data.api.model.MailAttrs
import li.lyc.lzuapp.data.api.model.MailDetail
import li.lyc.lzuapp.data.api.model.MailFolder
import li.lyc.lzuapp.data.api.model.MailFolderStats
import li.lyc.lzuapp.data.api.model.MailMessage
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/**
 * 邮箱仓库：getJumpMenu 换 Coremail sid（短时效），再走 Coremail JSON API。
 * sid 缓存 5 分钟（互斥保护，退出登录清空）；API 回 FA_ 前缀错误（会话失效）时静默换新 sid 重试一次；
 * 读操作网络错误重试 2 次（间隔 500ms），发信等写操作不做网络重试防止重复发送。
 */
class MailRepository(
    private val lzuApi: LzuApi,
    private val courseRepo: CourseRepository,
    private val coremail: CoremailApi = CoremailApi(),
) {

    sealed interface MailResult<out T> {
        data class Ok<T>(val data: T) : MailResult<T>
        data class Err(val message: String) : MailResult<Nothing>
    }

    private val sidMutex = Mutex()
    private var cachedSid: String? = null
    private var sidFetchedAt: Long = 0L

    /** 退出登录时清空内存中的 Coremail 会话 sid，防换号串用。 */
    suspend fun clearSession() = sidMutex.withLock {
        cachedSid = null
        sidFetchedAt = 0L
    }

    /** 文件夹 + 统计（fid -> 邮件数/未读数） */
    suspend fun folders(): MailResult<Pair<List<MailFolder>, Map<Int, MailFolderStats>>> =
        run { api, sid ->
            val folders = api.getAllFolders(sid).getOrThrow()
            val stats = api.getFolderStats(sid, folders.map { it.id }).getOrElse {
                if (it is CancellationException) throw it
                emptyMap()
            }
            val mapped = stats.mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to v } }.toMap()
            Result.success(folders to mapped)
        }

    suspend fun account(): MailResult<MailAttrs> = run { api, sid -> api.getAttrs(sid) }

    suspend fun messages(fid: Int, start: Int, limit: Int): MailResult<List<MailMessage>> =
        run { api, sid -> api.listMessages(sid, fid, start, limit) }

    suspend fun read(id: String): MailResult<MailDetail> =
        run { api, sid -> api.readMessage(sid, id, markRead = true) }

    /** 发送邮件（写操作禁用网络自动重试，避免超时重发产生重复邮件）。 */
    suspend fun send(to: List<String>, subject: String, content: String): MailResult<Unit> =
        run(retryOnNetwork = false) { api, sid -> api.sendMail(sid, to, subject, content) }

    /** 移入已删除（回收站） */
    suspend fun moveToTrash(id: String): MailResult<Unit> =
        run(retryOnNetwork = false) { api, sid -> api.moveToTrash(sid, id) }

    // ---------- 内部 ----------

    /** 取 sid：优先 5 分钟内的缓存，否则走完整 token 链换新 */
    private suspend fun freshSid(force: Boolean): String = sidMutex.withLock {
        val now = System.currentTimeMillis()
        val cached = cachedSid
        if (!force && cached != null && now - sidFetchedAt < 5 * 60_000) return@withLock cached
        val token = courseRepo.validAccessToken().getOrElse { throw it }
        val url = try {
            lzuApi.getMailJumpUrl(token).getOrThrow()
        } catch (e: ApiException) {
            // token 被拒（10004）：强制续约重试一次
            if (e.message?.startsWith("10004") == true) {
                lzuApi.getMailJumpUrl(courseRepo.forceAccessToken().getOrElse { throw it }).getOrThrow()
            } else throw e
        }
        val sid = extractSid(url) ?: throw ApiException("getJumpMenu: 无 sid")
        cachedSid = sid
        sidFetchedAt = System.currentTimeMillis()
        sid
    }

    private suspend fun <T> run(
        retryOnNetwork: Boolean = true,
        block: suspend (CoremailApi, String) -> Result<T>,
    ): MailResult<T> {
        var usedSid: String? = null
        return executeWithRetry(
            retryOnNetwork = retryOnNetwork,
            isAuthError = { it is ApiException && it.message?.startsWith("FA_") == true },
            onAuthError = {
                sidMutex.withLock {
                    if (usedSid == null || cachedSid == usedSid) {
                        cachedSid = null
                        sidFetchedAt = 0L
                    }
                }
            },
        ) {
            val sid = freshSid(force = false)
            usedSid = sid
            block(coremail, sid).getOrThrow()
        }.fold(
            onSuccess = { MailResult.Ok(it) },
            onFailure = { e ->
                when (e) {
                    is IOException -> MailResult.Err("无网络")
                    is ApiException -> MailResult.Err(
                        if (e.message?.startsWith("getJumpMenu") == true) "登录状态失效"
                        else "邮箱服务异常，请重试",
                    )
                    else -> MailResult.Err(e.message?.ifBlank { null } ?: "加载失败")
                }
            },
        )
    }

    companion object {
        internal fun extractSid(url: String): String? =
            url.toHttpUrlOrNull()?.queryParameter("sid")?.takeIf { it.isNotBlank() }
                ?: Regex("[?&]sid=([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
    }
}
