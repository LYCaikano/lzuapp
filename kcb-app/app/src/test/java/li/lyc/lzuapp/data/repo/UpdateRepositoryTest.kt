package li.lyc.lzuapp.data.repo

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class UpdateRepositoryTest {

    @Test
    fun versionNormalizationBetaDetectionAndUrlAllowlistWorkProperly() {
        assertEquals("0.3.5", UpdateRepository.normalizeVersion("v0.3.5"))
        assertEquals("0.3.5", UpdateRepository.normalizeVersion(" V0.3.5 "))
        assertEquals("0.3.6-beta-1", UpdateRepository.normalizeVersion("v0.3.6-beta-1"))

        assertTrue(UpdateRepository.isBetaRelease("v0.3.6-beta-1", prerelease = false))
        assertTrue(UpdateRepository.isBetaRelease("v0.3.6-rc1", prerelease = false))
        assertTrue(UpdateRepository.isBetaRelease("v0.3.6", prerelease = true))
        assertFalse(UpdateRepository.isBetaRelease("v0.3.6", prerelease = false))

        assertTrue(UpdateRepository.isAllowedDownloadUrl("https://github.com/LYCaikano/lzuapp/releases/download/v0.3.6/lzuapp-v0.3.6.apk"))
        assertTrue(UpdateRepository.isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/foo.apk"))
        assertTrue(UpdateRepository.isAllowedDownloadUrl("https://mirrors.lzu.edu.cn/github-release/lzuapp/v0.3.5/lzuapp-v0.3.5.apk"))
        assertFalse(UpdateRepository.isAllowedDownloadUrl("https://mirrors.lzu.edu.cn/other-repo/foo.apk"))
        assertFalse(UpdateRepository.isAllowedDownloadUrl("http://github.com/LYCaikano/lzuapp/releases/download/v0.3.6/lzuapp.apk"))
        assertFalse(UpdateRepository.isAllowedDownloadUrl("https://evil.example.com/lzuapp.apk"))

        assertEquals("lzuapp-v0.3.6.apk", UpdateRepository.sanitizeApkFileName("../../lzuapp-v0.3.6.apk"))
        assertEquals("lzuapp.apk", UpdateRepository.sanitizeApkFileName("lzuapp"))
    }

    @Test
    fun proxyPrefixNormalizationSilentlyAppendsSlashAndValidatesHttps() {
        assertEquals("https://ghfast.top/", UpdateRepository.normalizeProxyPrefix("https://ghfast.top"))
        assertEquals("https://ghfast.top/", UpdateRepository.normalizeProxyPrefix("https://ghfast.top/"))
        assertEquals("https://ghfast.top/", UpdateRepository.normalizeProxyPrefix("  ghfast.top  "))
        assertEquals("https://proxy.example.com/gh/", UpdateRepository.normalizeProxyPrefix("https://proxy.example.com/gh///"))
        assertEquals("https://ghfast.top/", UpdateRepository.normalizeProxyPrefix("https://ghfast.top?foo=1#bar"))

        assertNull(UpdateRepository.normalizeProxyPrefix(""))
        assertNull(UpdateRepository.normalizeProxyPrefix("   "))
        assertNull(UpdateRepository.normalizeProxyPrefix("http://ghfast.top/"))
        assertNull(UpdateRepository.normalizeProxyPrefix("not a valid url ://"))

        assertEquals(
            "https://ghfast.top/https://github.com/LYCaikano/lzuapp/releases/download/v0.3.5/lzuapp-v0.3.5.apk",
            UpdateRepository.applyGitHubProxy(
                "https://github.com/LYCaikano/lzuapp/releases/download/v0.3.5/lzuapp-v0.3.5.apk",
                "https://ghfast.top",
            ),
        )
    }

    @Test
    fun parseLzuMirrorHtmlSortsNumericVersionsAndExtractsApk() {
        val rootHtml = """
            <!DOCTYPE html>
            <html><body>
            <table id="list">
            <tbody>
            <tr><td colspan="2" class="link"><a href="../">Parent directory/</a></td><td class="size">-</td><td class="date">-</td></tr>
            <tr><td colspan="2" class="link"><a href="v0.3.5/" title="v0.3.5">v0.3.5/</a></td><td class="size">-</td><td class="date">2026-Dec-14 12:49</td></tr>
            <tr><td colspan="2" class="link"><a href="v0.3.10/" title="v0.3.10">v0.3.10/</a></td><td class="size">-</td><td class="date">2026-Dec-20 09:00</td></tr>
            <tr><td colspan="2" class="link"><a href="v0.3.11-beta-1/" title="v0.3.11-beta-1">v0.3.11-beta-1/</a></td><td class="size">-</td><td class="date">2026-Dec-21 10:00</td></tr>
            </tbody>
            </table>
            </body></html>
        """.trimIndent()

        val dirs = UpdateRepository.parseLzuMirrorVersionDirs(rootHtml)
        assertEquals(2, dirs.size)
        assertEquals("v0.3.10", dirs[0].tagName)
        assertEquals("v0.3.10/", dirs[0].href)
        assertEquals("2026-Dec-20 09:00", dirs[0].date)
        assertEquals("v0.3.5", dirs[1].tagName)

        val subHtml = """
            <!DOCTYPE html>
            <html><body>
            <table id="list">
            <tbody>
            <tr><td colspan="2" class="link"><a href="../">Parent directory/</a></td><td class="size">-</td><td class="date">-</td></tr>
            <tr><td colspan="2" class="link"><a href="lzuapp-v0.3.10.apk" title="lzuapp-v0.3.10.apk">lzuapp-v0.3.10.apk</a></td><td class="size">4.9 MiB</td><td class="date">2026-Dec-20 09:00</td></tr>
            </tbody>
            </table>
            </body></html>
        """.trimIndent()

        val apk = UpdateRepository.parseLzuMirrorApk(subHtml)
        assertNotNull(apk)
        assertEquals("lzuapp-v0.3.10.apk", apk?.fileName)
        assertEquals("lzuapp-v0.3.10.apk", apk?.href)
        assertEquals("4.9 MiB", apk?.sizeDisplay)
        assertEquals("2026-Dec-20 09:00", apk?.date)
    }

    @Test
    fun parseAndSelectRespectsBetaChannelDraftsAndMissingApk() {
        val raw = """
            [
              {
                "tag_name": "v0.3.7",
                "name": "Draft Release",
                "draft": true,
                "prerelease": false,
                "html_url": "https://github.com/LYCaikano/lzuapp/releases/tag/v0.3.7",
                "assets": [{"name": "lzuapp-v0.3.7.apk", "size": 100, "browser_download_url": "https://github.com/LYCaikano/lzuapp/releases/download/v0.3.7/lzuapp-v0.3.7.apk"}]
              },
              {
                "tag_name": "v0.3.6-beta-1",
                "name": "0.3.6 Beta 1",
                "body": "beta notes",
                "draft": false,
                "prerelease": true,
                "html_url": "https://github.com/LYCaikano/lzuapp/releases/tag/v0.3.6-beta-1",
                "assets": [{"name": "lzuapp-v0.3.6-beta-1.apk", "size": 200, "browser_download_url": "https://github.com/LYCaikano/lzuapp/releases/download/v0.3.6-beta-1/lzuapp-v0.3.6-beta-1.apk"}]
              },
              {
                "tag_name": "v0.3.6",
                "name": "0.3.6 building",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/LYCaikano/lzuapp/releases/tag/v0.3.6",
                "assets": []
              },
              {
                "tag_name": "v0.3.5",
                "name": "0.3.5",
                "body": "stable notes",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/LYCaikano/lzuapp/releases/tag/v0.3.5",
                "assets": [{"name": "lzuapp-v0.3.5.apk", "size": 300, "browser_download_url": "https://github.com/LYCaikano/lzuapp/releases/download/v0.3.5/lzuapp-v0.3.5.apk"}]
              }
            ]
        """.trimIndent()

        val releases = UpdateRepository.parseReleasesJson(raw)
        assertEquals(3, releases.size)

        // 正式版通道：跳过 draft、beta 和尚无 APK 的 v0.3.6，命中 v0.3.5
        assertNull(UpdateRepository.selectTargetRelease(releases, currentVersion = "0.3.5", includeBeta = false))
        val stableUpgrade = UpdateRepository.selectTargetRelease(releases, currentVersion = "0.3.4", includeBeta = false)
        assertNotNull(stableUpgrade)
        assertEquals("v0.3.5", stableUpgrade?.tagName)
        assertFalse(stableUpgrade!!.isBeta)

        // 开启 Beta 通道：命中 v0.3.6-beta-1
        val betaUpgrade = UpdateRepository.selectTargetRelease(releases, currentVersion = "0.3.5", includeBeta = true)
        assertNotNull(betaUpgrade)
        assertEquals("v0.3.6-beta-1", betaUpgrade?.tagName)
        assertTrue(betaUpgrade!!.isBeta)

        // 已经在 v0.3.6-beta-1 时不再提示重复更新
        assertNull(UpdateRepository.selectTargetRelease(releases, currentVersion = "0.3.6-beta-1", includeBeta = true))
    }

    @Test
    fun checkAndDownloadApkFromGitHubStreamsVerifiesZipHeaderAndCachesResult() = runTest {
        val tempDir = Files.createTempDirectory("lzuapp-update-test").toFile()
        try {
            MockWebServer().use { server ->
                server.start()
                val apkPayload = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(2048) { (it % 127).toByte() }
                val apkUrl = server.url("/download/lzuapp-v0.3.6.apk").toString()
                val releasesJson = """
                    [
                      {
                        "tag_name": "v0.3.6",
                        "name": "v0.3.6",
                        "body": "fix crash",
                        "draft": false,
                        "prerelease": false,
                        "html_url": "https://github.com/LYCaikano/lzuapp/releases/tag/v0.3.6",
                        "assets": [
                          {
                            "name": "lzuapp-v0.3.6.apk",
                            "size": ${apkPayload.size},
                            "browser_download_url": "$apkUrl"
                          }
                        ]
                      }
                    ]
                """.trimIndent()

                val repo = UpdateRepository(
                    updatesDir = tempDir,
                    baseClient = OkHttpClient(),
                    releasesApiUrl = server.url("/releases").toString(),
                    urlValidator = { it.startsWith("http://") || it.startsWith("https://") },
                )

                // 1) 限流 403 返回 rateLimited = true
                server.enqueue(MockResponse().setResponseCode(403))
                val rateLimited = repo.checkForUpdate(
                    source = UpdateSource.GITHUB,
                    includeBeta = false,
                    currentVersion = "0.3.5",
                )
                assertTrue(rateLimited is UpdateCheckResult.Error && rateLimited.rateLimited)

                // 2) 正常发现新版本
                server.enqueue(MockResponse().setBody(releasesJson))
                val check = repo.checkForUpdate(
                    source = UpdateSource.GITHUB,
                    includeBeta = false,
                    currentVersion = "0.3.5",
                )
                assertTrue(check is UpdateCheckResult.UpdateAvailable)
                val release = (check as UpdateCheckResult.UpdateAvailable).release
                assertEquals("0.3.6", release.version)
                assertEquals(UpdateSource.GITHUB, release.source)

                // 3) 拒绝非法（非 ZIP/APK 头）的响应
                server.enqueue(MockResponse().setBody("<html>not an apk</html>"))
                val badDownload = repo.downloadApk(release) { _, _ -> }
                assertTrue(badDownload.isFailure)

                // 4) 拒绝无效代理地址（明文 http）
                val badProxy = repo.downloadApk(release, githubProxyPrefix = "http://insecure.proxy/") { _, _ -> }
                assertTrue(badProxy.isFailure)

                // 5) 正常流式下载 + 进度回调 + 复用本地缓存
                server.enqueue(MockResponse().setBody(Buffer().write(apkPayload)))
                val progressTicks = mutableListOf<Pair<Long, Long>>()
                val downloaded = repo.downloadApk(release) { d, t -> progressTicks.add(d to t) }
                assertTrue(downloaded.isSuccess)
                val apkFile = downloaded.getOrThrow()
                assertEquals(apkPayload.size.toLong(), apkFile.length())
                assertTrue(progressTicks.isNotEmpty())
                assertEquals(apkPayload.size.toLong(), progressTicks.last().first)

                // 二次调用直接命中缓存（不再请求 server）
                val requestCountBeforeCache = server.requestCount
                val cached = repo.downloadApk(release) { _, _ -> }
                assertTrue(cached.isSuccess)
                assertEquals(requestCountBeforeCache, server.requestCount)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun checkAndDownloadApkFromLzuMirrorEndToEnd() = runTest {
        val tempDir = Files.createTempDirectory("lzuapp-mirror-test").toFile()
        try {
            MockWebServer().use { server ->
                server.start()
                val apkPayload = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(1024) { 7 }
                val rootHtml = """
                    <table id="list">
                    <tr><td colspan="2" class="link"><a href="../">Parent directory/</a></td><td class="size">-</td><td class="date">-</td></tr>
                    <tr><td colspan="2" class="link"><a href="v0.3.6/" title="v0.3.6">v0.3.6/</a></td><td class="size">-</td><td class="date">2026-Dec-15 08:00</td></tr>
                    </table>
                """.trimIndent()
                val subHtml = """
                    <table id="list">
                    <tr><td colspan="2" class="link"><a href="lzuapp-v0.3.6.apk" title="lzuapp-v0.3.6.apk">lzuapp-v0.3.6.apk</a></td><td class="size">5.0 MiB</td><td class="date">2026-Dec-15 08:00</td></tr>
                    </table>
                """.trimIndent()

                val repo = UpdateRepository(
                    updatesDir = tempDir,
                    baseClient = OkHttpClient(),
                    lzuMirrorBaseUrl = server.url("/github-release/lzuapp/").toString(),
                    urlValidator = { it.startsWith("http://") || it.startsWith("https://") },
                )

                // 1) 版本一致时返回 UpToDate
                server.enqueue(MockResponse().setBody(rootHtml))
                server.enqueue(MockResponse().setBody(subHtml))
                val upToDate = repo.checkForUpdate(source = UpdateSource.LZU_MIRROR, currentVersion = "0.3.6")
                assertTrue(upToDate is UpdateCheckResult.UpToDate)

                // 2) 发现镜像站新版本并成功下载（且 LZU 镜像源不受 githubProxyPrefix 影响）
                server.enqueue(MockResponse().setBody(rootHtml))
                server.enqueue(MockResponse().setBody(subHtml))
                val available = repo.checkForUpdate(source = UpdateSource.LZU_MIRROR, currentVersion = "0.3.5")
                assertTrue(available is UpdateCheckResult.UpdateAvailable)
                val release = (available as UpdateCheckResult.UpdateAvailable).release
                assertEquals(UpdateSource.LZU_MIRROR, release.source)
                assertEquals("v0.3.6", release.tagName)
                assertEquals("lzuapp-v0.3.6.apk", release.apkName)
                assertFalse(release.isBeta)

                server.enqueue(MockResponse().setBody(Buffer().write(apkPayload)))
                val downloaded = repo.downloadApk(
                    release = release,
                    githubProxyPrefix = "https://ghfast.top",
                ) { _, _ -> }
                assertTrue(downloaded.isSuccess)
                assertEquals(apkPayload.size.toLong(), downloaded.getOrThrow().length())
                // 验证确实直连了镜像站子目录路径，未拼接 GitHub 代理
                repeat(4) { server.takeRequest() }
                val dlReq = server.takeRequest()
                assertEquals("/github-release/lzuapp/v0.3.6/lzuapp-v0.3.6.apk", dlReq.path)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
