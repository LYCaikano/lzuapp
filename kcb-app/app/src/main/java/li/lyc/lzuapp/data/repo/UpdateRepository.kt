package li.lyc.lzuapp.data.repo

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import li.lyc.lzuapp.BuildConfig
import li.lyc.lzuapp.net.newDebugTlsCall
import li.lyc.lzuapp.util.str
import li.lyc.lzuapp.util.strOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/** 更新源类型：兰州大学开源镜像站（仅最新正式版）或 GitHub Releases。 */
enum class UpdateSource(val label: String) {
    LZU_MIRROR("LZU 镜像源"),
    GITHUB("GitHub"),
}

/** 发布版本元数据（统一承载 LZU 镜像源与 GitHub Releases 结果）。 */
data class AppRelease(
    val tagName: String,
    val version: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val isBeta: Boolean,
    val apkName: String?,
    val apkDownloadUrl: String?,
    val apkSize: Long,
    val publishedAt: String,
    val source: UpdateSource = UpdateSource.GITHUB,
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val release: AppRelease) : UpdateCheckResult
    data class UpToDate(val currentVersion: String) : UpdateCheckResult
    data class Error(val message: String, val rateLimited: Boolean = false) : UpdateCheckResult
}

/**
 * 应用更新仓库（支持 LZU 开源镜像站 + GitHub Releases + 自定义 GitHub 下载代理）：
 * - LZU 镜像源（https://mirrors.lzu.edu.cn/github-release/lzuapp/）：仅同步最新正式 Release，校内高速免限流
 * - GitHub 源：支持正式版/Beta 预发布通道；开启代理时将 APK 下载链接经用户代理前缀转发
 * - 应用内流式下载 APK 至 `cacheDir/updates/`，校验 ZIP/APK 头与文件大小后交由系统安装器安装
 */
class UpdateRepository internal constructor(
    private val updatesDir: File,
    baseClient: OkHttpClient,
    private val releasesApiUrl: String = DEFAULT_RELEASES_API,
    private val lzuMirrorBaseUrl: String = LZU_MIRROR_BASE_URL,
    private val urlValidator: (String) -> Boolean = ::isAllowedDownloadUrl,
) {
    constructor(context: Context, baseClient: OkHttpClient) : this(
        updatesDir = File(context.cacheDir, "updates"),
        baseClient = baseClient,
    )

    // 仅允许同协议（HTTPS→HTTPS）重定向，防止下载链接降级到明文 HTTP；按需初始化避免冷启动开销
    private val apiClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    /**
     * 检查更新：
     * - [source] == [UpdateSource.LZU_MIRROR]：解析兰州大学镜像站目录（仅最新正式版）
     * - [source] == [UpdateSource.GITHUB]：拉取 GitHub Releases（按 [includeBeta] 决定是否含 Beta）
     */
    suspend fun checkForUpdate(
        source: UpdateSource,
        includeBeta: Boolean = false,
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): UpdateCheckResult = when (source) {
        UpdateSource.LZU_MIRROR -> checkLzuMirror(currentVersion)
        UpdateSource.GITHUB -> checkGitHub(includeBeta, currentVersion)
    }

    private suspend fun checkLzuMirror(currentVersion: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            try {
                val base = ensureTrailingSlash(lzuMirrorBaseUrl)
                val rootHtml = fetchText(base, currentVersion)
                    ?: return@withContext UpdateCheckResult.Error("无法访问 LZU 镜像源，请稍后重试")
                val versionDirs = parseLzuMirrorVersionDirs(rootHtml)
                if (versionDirs.isEmpty()) {
                    return@withContext UpdateCheckResult.UpToDate(normalizeVersion(currentVersion))
                }
                val latestDir = versionDirs.first()
                val dirUrl = "$base${latestDir.href}"
                val subHtml = fetchText(dirUrl, currentVersion)
                    ?: return@withContext UpdateCheckResult.Error("读取 LZU 镜像目录失败，请稍后重试")
                val apkEntry = parseLzuMirrorApk(subHtml)
                    ?: return@withContext UpdateCheckResult.UpToDate(normalizeVersion(currentVersion))

                val apkUrl = "$dirUrl${apkEntry.href}"
                if (!urlValidator(apkUrl)) {
                    return@withContext UpdateCheckResult.Error("镜像站安装包地址异常")
                }
                val version = normalizeVersion(latestDir.tagName)
                if (version == normalizeVersion(currentVersion)) {
                    return@withContext UpdateCheckResult.UpToDate(normalizeVersion(currentVersion))
                }
                val body = buildString {
                    append("来源：兰州大学开源社区镜像站（mirrors.lzu.edu.cn）")
                    if (apkEntry.sizeDisplay.isNotBlank()) append("\n安装包大小：约 ${apkEntry.sizeDisplay}")
                    val date = apkEntry.date.ifBlank { latestDir.date }
                    if (date.isNotBlank()) append("\n镜像同步时间：$date")
                }
                UpdateCheckResult.UpdateAvailable(
                    AppRelease(
                        tagName = latestDir.tagName,
                        version = version,
                        name = latestDir.tagName,
                        body = body,
                        htmlUrl = dirUrl,
                        isBeta = false,
                        apkName = apkEntry.fileName,
                        apkDownloadUrl = apkUrl,
                        apkSize = 0L,
                        publishedAt = apkEntry.date.ifBlank { latestDir.date },
                        source = UpdateSource.LZU_MIRROR,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                UpdateCheckResult.Error("连接 LZU 镜像源失败，请检查网络")
            } catch (e: Exception) {
                UpdateCheckResult.Error(e.message?.ifBlank { null } ?: "检查更新失败")
            }
        }

    private fun fetchText(url: String, currentVersion: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "lzuapp/$currentVersion")
            .build()
        apiClient.newDebugTlsCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            return resp.body?.string().orEmpty()
        }
    }

    private suspend fun checkGitHub(
        includeBeta: Boolean,
        currentVersion: String,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(releasesApiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "lzuapp/$currentVersion")
                .build()
            apiClient.newDebugTlsCall(req).execute().use { resp ->
                if (resp.code == 403 || resp.code == 429) {
                    return@withContext UpdateCheckResult.Error("GitHub 接口请求受限，请稍后再试", rateLimited = true)
                }
                if (!resp.isSuccessful) {
                    return@withContext UpdateCheckResult.Error("检查更新失败（HTTP ${resp.code}）")
                }
                val body = resp.body?.string().orEmpty()
                val releases = parseReleasesJson(body, urlValidator)
                val target = selectTargetRelease(releases, currentVersion, includeBeta)
                if (target != null) {
                    UpdateCheckResult.UpdateAvailable(target)
                } else {
                    UpdateCheckResult.UpToDate(normalizeVersion(currentVersion))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            UpdateCheckResult.Error("网络连接失败，请稍后重试")
        } catch (e: Exception) {
            UpdateCheckResult.Error(e.message?.ifBlank { null } ?: "检查更新失败")
        }
    }

    /**
     * 流式下载指定版本的 APK 到应用私有缓存目录（`cacheDir/updates/`），支持实时进度与协程取消。
     * - GitHub 源且开启 [githubProxyPrefix] 时自动将下载地址格式化为 `${proxyPrefix}${apkDownloadUrl}`
     * - 若本地已缓存同版本完整 APK，直接复用避免重复下载
     */
    suspend fun downloadApk(
        release: AppRelease,
        githubProxyPrefix: String? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val rawDownloadUrl = release.apkDownloadUrl
        if (rawDownloadUrl.isNullOrBlank() || !urlValidator(rawDownloadUrl)) {
            return@withContext Result.failure(IllegalArgumentException("该版本暂无可用的安装包下载地址"))
        }
        val effectiveUrl = if (release.source == UpdateSource.GITHUB && !githubProxyPrefix.isNullOrBlank()) {
            val normalizedProxy = normalizeProxyPrefix(githubProxyPrefix)
                ?: return@withContext Result.failure(IllegalArgumentException("GitHub 代理地址格式无效"))
            applyGitHubProxy(rawDownloadUrl, normalizedProxy)
        } else {
            rawDownloadUrl
        }

        val fileName = sanitizeApkFileName(release.apkName ?: "lzuapp-${release.tagName}.apk")
        updatesDir.mkdirs()
        val targetFile = File(updatesDir, fileName)
        val tempFile = File(updatesDir, "$fileName.part")

        // 已下载过同版本且校验通过的 APK 直接复用（如授权未知来源安装后返回场景）
        if (targetFile.exists() && isValidApkFile(targetFile, release.apkSize)) {
            val size = targetFile.length()
            onProgress(size, size)
            return@withContext Result.success(targetFile)
        }

        // 清理其他旧版本缓存与残留临时文件
        updatesDir.listFiles()?.forEach { f ->
            if (f.name != fileName) runCatching { f.delete() }
        }
        runCatching { targetFile.delete() }

        try {
            val req = Request.Builder()
                .url(effectiveUrl)
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "lzuapp/${BuildConfig.VERSION_NAME}")
                .build()
            downloadClient.newDebugTlsCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IOException("下载失败（HTTP ${resp.code}）"))
                }
                val body = resp.body ?: return@withContext Result.failure(IOException("安装包响应为空"))
                val total = body.contentLength().takeIf { it > 0L } ?: release.apkSize.coerceAtLeast(0L)
                var downloaded = 0L
                var lastReportAt = 0L
                onProgress(0L, total)

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportAt >= 80L || (total > 0L && downloaded >= total)) {
                                lastReportAt = now
                                onProgress(downloaded, total)
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(downloaded, if (total > 0L) total else downloaded)

                if (!isValidApkFile(tempFile, expectedSize = total.takeIf { it > 0L } ?: release.apkSize)) {
                    runCatching { tempFile.delete() }
                    return@withContext Result.failure(IOException("安装包校验失败，请重试或前往浏览器下载"))
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                Result.success(targetFile)
            }
        } catch (e: CancellationException) {
            runCatching { tempFile.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { tempFile.delete() }
            Result.failure(e)
        }
    }

    /** 异步清理缓存目录中的历史安装包（如已完成安装后的旧缓存）。 */
    suspend fun cleanCachedApks() = withContext(Dispatchers.IO) {
        runCatching {
            updatesDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") || System.currentTimeMillis() - f.lastModified() > 24 * 3600_000L) {
                    f.delete()
                }
            }
        }
    }

    internal data class MirrorDirEntry(
        val tagName: String,
        val href: String,
        val date: String,
    )

    internal data class MirrorApkEntry(
        val fileName: String,
        val href: String,
        val sizeDisplay: String,
        val date: String,
    )

    companion object {
        const val REPO_OWNER = "LYCaikano"
        const val REPO_NAME = "lzuapp"
        const val RELEASES_WEB_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"
        const val DEFAULT_RELEASES_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=20"
        const val LZU_MIRROR_BASE_URL = "https://mirrors.lzu.edu.cn/github-release/lzuapp/"
        const val DEFAULT_PROXY_PLACEHOLDER = "https://ghfast.top/"

        private val json = Json { ignoreUnknownKeys = true }
        private val BETA_TAG_PATTERN = Regex("""(?i)(?:^|[-._])(beta|alpha|rc|preview|dev)(?:[-._\d]|$)""")
        private val VERSION_TAG_PATTERN = Regex("""^[vV]?\d+(?:\.\d+)*$""")
        private val APK_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04) // ZIP/APK 头 "PK\x03\x04"

        // 匹配兰州大学镜像站 fancyindex 表格行（<tr>...<a href="...">...<td class="size">...<td class="date">...）
        private val MIRROR_ROW_REGEX = Regex(
            """<tr\b[^>]*>.*?<a\s+[^>]*href="([^"?#]+)"[^>]*>.*?</a>.*?<td[^>]*class="size"[^>]*>([^<]*)</td>.*?<td[^>]*class="date"[^>]*>([^<]*)</td>.*?</tr>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val ANCHOR_HREF_REGEX = Regex("""<a\s+[^>]*href="([^"?#]+)"[^>]*>""", RegexOption.IGNORE_CASE)

        /** 统一去掉前导 v/V 与空白，便于与 BuildConfig.VERSION_NAME 直接比对。 */
        fun normalizeVersion(raw: String): String =
            raw.trim().removePrefix("v").removePrefix("V").trim()

        fun isBetaRelease(tagName: String, prerelease: Boolean): Boolean =
            prerelease || BETA_TAG_PATTERN.containsMatchIn(tagName)

        private fun ensureTrailingSlash(url: String): String =
            if (url.endsWith("/")) url else "$url/"

        /**
         * 静默格式化 GitHub 代理地址：
         * - 去除首尾空白
         * - 未写协议时自动补全 https://
         * - 仅允许合法 https:// 地址（符合应用明文流量安全配置）
         * - 末尾未带 `/` 自动补 `/`（如 `https://ghfast.top` → `https://ghfast.top/`）
         */
        fun normalizeProxyPrefix(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            val parsed = withScheme.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "https") return null
            val base = parsed.newBuilder().query(null).fragment(null).build().toString()
            return base.trimEnd('/') + "/"
        }

        /** 将 GitHub 原始下载链接拼接到已规范化的代理前缀后。 */
        fun applyGitHubProxy(downloadUrl: String, normalizedProxyPrefix: String): String =
            ensureTrailingSlash(normalizedProxyPrefix) + downloadUrl

        /** 仅允许 HTTPS 且指向 GitHub 官方发布域或兰州大学镜像站的安装包链接。 */
        fun isAllowedDownloadUrl(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            if (parsed.scheme != "https") return false
            val host = parsed.host.lowercase()
            return host == "github.com" ||
                host.endsWith(".github.com") ||
                host == "githubusercontent.com" ||
                host.endsWith(".githubusercontent.com") ||
                (host == "mirrors.lzu.edu.cn" && parsed.encodedPath.startsWith("/github-release/lzuapp/"))
        }

        fun sanitizeApkFileName(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
                .trimStart('.')
                .ifBlank { "lzuapp-update.apk" }
            return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
        }

        /** 按语义化数字段比较版本号（用于镜像站存在多个版本目录时取最新正式版）。 */
        internal fun compareNumericVersions(a: String, b: String): Int {
            val pa = normalizeVersion(a).split('.').map { it.toIntOrNull() ?: 0 }
            val pb = normalizeVersion(b).split('.').map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(pa.size, pb.size)
            for (i in 0 until maxLen) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return a.compareTo(b)
        }

        /**
         * 解析兰州大学镜像站根目录 HTML 中的正式版本子目录（如 `v0.3.5/`），
         * 过滤上级目录与非正式版本并按版本号降序排列。
         */
        internal fun parseLzuMirrorVersionDirs(html: String): List<MirrorDirEntry> {
            val entries = mutableListOf<MirrorDirEntry>()
            val seen = HashSet<String>()
            MIRROR_ROW_REGEX.findAll(html).forEach { m ->
                val href = m.groupValues[1].trim()
                val date = m.groupValues[3].trim().takeUnless { it == "-" }.orEmpty()
                parseVersionDirHref(href, date)?.let { entry ->
                    if (seen.add(entry.tagName)) entries.add(entry)
                }
            }
            // 兜底：若镜像页结构变更未命中完整 tr，则退化从 <a> 提取
            if (entries.isEmpty()) {
                ANCHOR_HREF_REGEX.findAll(html).forEach { m ->
                    val href = m.groupValues[1].trim()
                    parseVersionDirHref(href, "")?.let { entry ->
                        if (seen.add(entry.tagName)) entries.add(entry)
                    }
                }
            }
            return entries.sortedWith { x, y -> compareNumericVersions(y.tagName, x.tagName) }
        }

        private fun parseVersionDirHref(href: String, date: String): MirrorDirEntry? {
            if (!href.endsWith("/") || href.startsWith("/") || href.startsWith(".") || "://" in href) return null
            val rawName = href.removeSuffix("/")
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName).trim()
            if (decoded.isEmpty() || '/' in decoded || isBetaRelease(decoded, prerelease = false)) return null
            if (!VERSION_TAG_PATTERN.matches(decoded)) return null
            return MirrorDirEntry(tagName = decoded, href = href, date = date)
        }

        /** 解析兰州大学镜像站版本目录 HTML 中的 `.apk` 文件条目。 */
        internal fun parseLzuMirrorApk(html: String): MirrorApkEntry? {
            MIRROR_ROW_REGEX.findAll(html).forEach { m ->
                val href = m.groupValues[1].trim()
                val size = m.groupValues[2].trim().takeUnless { it == "-" }.orEmpty()
                val date = m.groupValues[3].trim().takeUnless { it == "-" }.orEmpty()
                parseApkHref(href, size, date)?.let { return it }
            }
            ANCHOR_HREF_REGEX.findAll(html).forEach { m ->
                parseApkHref(m.groupValues[1].trim(), "", "")?.let { return it }
            }
            return null
        }

        private fun parseApkHref(href: String, sizeDisplay: String, date: String): MirrorApkEntry? {
            if (!href.endsWith(".apk", ignoreCase = true)) return null
            if (href.startsWith("/") || href.startsWith(".") || "://" in href || '/' in href) return null
            val decoded = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href).trim()
            if (decoded.isEmpty()) return null
            return MirrorApkEntry(fileName = decoded, href = href, sizeDisplay = sizeDisplay, date = date)
        }

        internal fun parseReleasesJson(
            rawJson: String,
            urlValidator: (String) -> Boolean = ::isAllowedDownloadUrl,
        ): List<AppRelease> {
            val arr = json.parseToJsonElement(rawJson) as? JsonArray ?: return emptyList()
            return arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val draft = (obj["draft"] as? JsonPrimitive)?.booleanOrNull == true
                if (draft) return@mapNotNull null
                val tagName = obj.str("tag_name").trim()
                if (tagName.isEmpty()) return@mapNotNull null
                val prerelease = (obj["prerelease"] as? JsonPrimitive)?.booleanOrNull == true
                val assets = obj["assets"] as? JsonArray
                val apkAsset = assets?.asSequence()
                    ?.mapNotNull { it as? JsonObject }
                    ?.firstOrNull { asset ->
                        val name = asset.str("name")
                        val dl = asset.str("browser_download_url")
                        name.endsWith(".apk", ignoreCase = true) && dl.isNotBlank() && urlValidator(dl)
                    }
                val apkName = apkAsset?.strOrNull("name")
                val apkDownloadUrl = apkAsset?.strOrNull("browser_download_url")
                val apkSize = (apkAsset?.get("size") as? JsonPrimitive)?.longOrNull ?: 0L
                AppRelease(
                    tagName = tagName,
                    version = normalizeVersion(tagName),
                    name = obj.str("name").ifBlank { tagName },
                    body = obj.str("body").trim(),
                    htmlUrl = obj.str("html_url").ifBlank { RELEASES_WEB_URL },
                    isBeta = isBetaRelease(tagName, prerelease),
                    apkName = apkName,
                    apkDownloadUrl = apkDownloadUrl,
                    apkSize = apkSize,
                    publishedAt = obj.str("published_at"),
                    source = UpdateSource.GITHUB,
                )
            }
        }

        /**
         * 选出最新一个符合通道要求且已有可用 APK 的发布版本；
         * 直接比对归一化版本号与当前版本是否不同，不同则返回该版本，相同返回 null。
         */
        fun selectTargetRelease(
            releases: List<AppRelease>,
            currentVersion: String,
            includeBeta: Boolean,
        ): AppRelease? {
            val eligible = releases.filter { (includeBeta || !it.isBeta) && !it.apkDownloadUrl.isNullOrBlank() }
            val latest = eligible.firstOrNull() ?: return null
            return if (normalizeVersion(latest.version) != normalizeVersion(currentVersion)) latest else null
        }

        internal fun isValidApkFile(file: File, expectedSize: Long): Boolean {
            if (!file.isFile) return false
            val len = file.length()
            if (len < APK_MAGIC.size) return false
            if (expectedSize > 0L && len != expectedSize) return false
            val header = ByteArray(APK_MAGIC.size)
            val read = runCatching {
                file.inputStream().use { it.read(header) }
            }.getOrDefault(0)
            return read == APK_MAGIC.size && header.contentEquals(APK_MAGIC)
        }
    }
}
