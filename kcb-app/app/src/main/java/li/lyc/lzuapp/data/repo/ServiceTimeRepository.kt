package li.lyc.lzuapp.data.repo

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import li.lyc.lzuapp.data.api.ApiException
import li.lyc.lzuapp.data.api.LzuApi
import java.io.File
import java.io.IOException
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * 服务时间仓库：拉取学校公开静态 HTML 并以纯 Kotlin 解析，附带本地离线缓存。
 * 缓存目录使用 noBackupFilesDir，写入采用 `.tmp` + 原子重命名。
 */
class ServiceTimeRepository(
    context: Context,
    private val api: LzuApi,
) {
    private val cacheFile = File(context.noBackupFilesDir, "service_time_cache.html")
    private val metaFile = File(context.noBackupFilesDir, "service_time_cache.meta")

    sealed interface ServiceTimeResult {
        data class Ok(
            val page: ServiceTimePage,
            val fromCache: Boolean,
            val lastModified: String?,
            val staleNotice: String? = null,
        ) : ServiceTimeResult

        data class Err(val message: String) : ServiceTimeResult
    }

    suspend fun readCache(): ServiceTimeResult.Ok? = withContext(Dispatchers.IO) {
        runCatching {
            if (!cacheFile.isFile || cacheFile.length() == 0L || cacheFile.length() > LzuApi.MAX_SERVICE_TIME_HTML_BYTES) {
                return@runCatching null
            }
            val html = cacheFile.readText(Charsets.UTF_8)
            val page = ServiceTimeParser.parse(html)
            if (page.tabs.isEmpty()) return@runCatching null
            val meta = metaFile.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.ifBlank { null }
            ServiceTimeResult.Ok(
                page = page,
                fromCache = true,
                lastModified = meta,
            )
        }.getOrNull()
    }

    suspend fun fetch(): ServiceTimeResult {
        val fetched = executeWithRetry(
            retryOnNetwork = true,
            isAuthError = { false },
            onAuthError = {},
        ) {
            api.getServiceTimeHtml().getOrThrow()
        }
        return fetched.fold(
            onSuccess = { raw ->
                val page = ServiceTimeParser.parse(raw.html)
                if (page.tabs.isEmpty()) {
                    return fallbackOrError("服务时间页面解析失败")
                }
                val formattedDate = formatLastModified(raw.lastModified)
                saveCache(raw.html, formattedDate)
                ServiceTimeResult.Ok(
                    page = page,
                    fromCache = false,
                    lastModified = formattedDate,
                )
            },
            onFailure = { e ->
                val msg = when (e) {
                    is IOException -> "无网络"
                    is ApiException -> friendlyMessage(e.message)
                    else -> e.message?.ifBlank { null } ?: "加载失败"
                }
                fallbackOrError(msg)
            },
        )
    }

    private suspend fun fallbackOrError(errorMessage: String): ServiceTimeResult {
        val cached = readCache()
        return if (cached != null) {
            cached.copy(
                fromCache = true,
                staleNotice = "$errorMessage，当前显示缓存数据",
            )
        } else {
            ServiceTimeResult.Err(errorMessage)
        }
    }

    private suspend fun saveCache(html: String, lastModified: String?) = withContext(Dispatchers.IO) {
        runCatching {
            writeAtomic(cacheFile, html)
            if (lastModified != null) {
                writeAtomic(metaFile, lastModified)
            } else if (metaFile.exists()) {
                metaFile.delete()
            }
        }
    }

    private fun writeAtomic(target: File, content: String) {
        val parent = target.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                error("Failed to rename ${tmp.name} -> ${target.name}")
            }
        }
    }

    private fun friendlyMessage(raw: String?): String = when {
        raw.isNullOrBlank() -> "加载失败"
        raw.startsWith("HTTP 5") -> "学校服务时间页面暂不可用，请稍后再试"
        else -> raw
    }

    companion object {
        private val DISPLAY_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        internal fun formatLastModified(raw: String?): String? {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching {
                ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .withZoneSameInstant(ZoneId.systemDefault())
                    .format(DISPLAY_DATE)
            }.getOrNull()
        }
    }
}
