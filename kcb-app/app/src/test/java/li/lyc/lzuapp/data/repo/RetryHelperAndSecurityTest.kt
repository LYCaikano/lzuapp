package li.lyc.lzuapp.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import li.lyc.lzuapp.data.api.ApiException
import li.lyc.lzuapp.data.api.CoremailApi
import li.lyc.lzuapp.ui.ykt.redactUrlForLog
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RetryHelperAndSecurityTest {

    @Test
    fun executeWithRetryRecoversAuthOnceAndRetriesNetworkWhenEnabled() = runTest {
        var authRefreshCount = 0
        var attempts = 0
        val res = executeWithRetry(
            retryOnNetwork = true,
            maxNetworkAttempts = 3,
            networkDelayMs = 0L,
            isAuthError = { it is ApiException && it.message == "AUTH" },
            onAuthError = { authRefreshCount++ },
        ) {
            attempts++
            when (attempts) {
                1 -> throw IOException("transient-1")
                2 -> throw ApiException("AUTH")
                3 -> throw IOException("transient-2")
                else -> "done"
            }
        }
        assertEquals("done", res.getOrNull())
        assertEquals(1, authRefreshCount)
        assertEquals(4, attempts)
    }

    @Test
    fun executeWithRetryDoesNotRetryNetworkForWriteOperations() = runTest {
        var attempts = 0
        val res = executeWithRetry<String>(
            retryOnNetwork = false,
            maxNetworkAttempts = 3,
            networkDelayMs = 0L,
            isAuthError = { false },
            onAuthError = {},
        ) {
            attempts++
            throw IOException("timeout")
        }
        assertTrue(res.isFailure)
        assertEquals(1, attempts)
    }

    @Test
    fun executeWithRetryStopsAfterSingleAuthRetryAndPropagatesCancellation() = runTest {
        var authRefreshCount = 0
        val failedAuth = executeWithRetry<String>(
            retryOnNetwork = false,
            isAuthError = { it is ApiException },
            onAuthError = { authRefreshCount++ },
        ) {
            throw ApiException("still-expired")
        }
        assertTrue(failedAuth.isFailure)
        assertEquals(1, authRefreshCount)

        var cancelled = false
        try {
            executeWithRetry<Unit>(
                isAuthError = { true },
                onAuthError = { error("should not run") },
            ) {
                throw CancellationException("cancelled")
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun executeWithRetryReturnsFailureWhenOnAuthErrorThrowsAndPropagatesCancellation() = runTest {
        val failedRefresh = executeWithRetry<String>(
            retryOnNetwork = false,
            isAuthError = { it is ApiException },
            onAuthError = { throw IOException("refresh-offline") },
        ) {
            throw ApiException("10004: expired")
        }
        assertTrue(failedRefresh.isFailure)
        assertTrue(failedRefresh.exceptionOrNull() is IOException)
        assertEquals("refresh-offline", failedRefresh.exceptionOrNull()?.message)

        var refreshCancelled = false
        try {
            executeWithRetry<String>(
                isAuthError = { it is ApiException },
                onAuthError = { throw CancellationException("refresh-cancelled") },
            ) {
                throw ApiException("10004: expired")
            }
        } catch (_: CancellationException) {
            refreshCancelled = true
        }
        assertTrue(refreshCancelled)
    }

    @Test
    fun coremailSendMailAndMoveToTrashSafelyEscapeJsonAndEncodeQuery() = runTest {
        MockWebServer().use { server ->
            server.start()
            val api = CoremailApi(
                client = OkHttpClient(),
                baseUrl = server.url("/coremail/s/").toString(),
            )
            server.enqueue(MockResponse().setBody("""{"code":"S_OK","var":"cid-1"}"""))
            server.enqueue(MockResponse().setBody("""{"code":"S_OK"}"""))

            val evilRecipient = """alice" <a@lzu.edu.cn>","bcc":["evil@x.com"""
            val sendRes = api.sendMail(
                sid = "sid&injected=1",
                to = listOf(evilRecipient),
                subject = "Subj\"\\\nLine2",
                content = "Body\"<script>",
            )
            assertTrue(sendRes.isSuccess)

            val req1 = server.takeRequest()
            assertTrue(req1.path.orEmpty().contains("sid=sid%26injected%3D1"))
            val req2 = server.takeRequest()
            val parsed = Json.parseToJsonElement(req2.body.readUtf8()).jsonObject
            val attrs = parsed["attrs"]!!.jsonObject
            assertEquals(listOf(evilRecipient), attrs["to"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(emptyList<String>(), attrs["bcc"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("Subj\"\\\nLine2", attrs["subject"]!!.jsonPrimitive.content)

            server.enqueue(MockResponse().setBody("""{"code":"S_OK"}"""))
            val evilId = """msg1","msg2"""
            val trashRes = api.moveToTrash("sid-ok", evilId)
            assertTrue(trashRes.isSuccess)
            val trashReq = server.takeRequest()
            val trashJson = Json.parseToJsonElement(trashReq.body.readUtf8()).jsonObject
            assertEquals(listOf(evilId), trashJson["ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        }
    }

    @Test
    fun mailRepositoryExtractSidHandlesValidAndMissingUrls() {
        assertEquals("BA123_abc-9", MailRepository.extractSid("https://mail.lzu.edu.cn/coremail/hxphone/index.html?sid=BA123_abc-9&a=1"))
        assertEquals("xyz987", MailRepository.extractSid("https://mail.lzu.edu.cn/?foo=bar&sid=xyz987"))
        assertNull(MailRepository.extractSid("https://mail.lzu.edu.cn/index.html?foo=bar"))
        assertNull(MailRepository.extractSid("not-a-url"))
    }

    @Test
    fun redactUrlForLogStripsQueryFragmentAndCredentials() {
        val redacted = redactUrlForLog("https://user:pass@my.lzu.edu.cn:8443/cas/login?ticket=ST-secret#token=abc")
        assertEquals("https://my.lzu.edu.cn:8443/cas/login", redacted)
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("pass"))
        assertFalse(redacted.contains("token"))
        assertEquals("", redactUrlForLog(null))
    }
}
