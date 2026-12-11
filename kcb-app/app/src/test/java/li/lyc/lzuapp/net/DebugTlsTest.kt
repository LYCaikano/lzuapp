package li.lyc.lzuapp.net

import java.io.IOException
import javax.net.ssl.HttpsURLConnection
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class DebugTlsTest {
    @After
    fun restoreSecureDefaults() {
        DebugTls.setEnabled(false)
    }

    private fun server(host: String = "localhost"): Pair<MockWebServer, HeldCertificate> {
        val certificate = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).build()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val server = MockWebServer()
        server.useHttps(tls.sslSocketFactory(), false)
        server.start()
        return server to certificate
    }

    @Test
    fun defaultOffRejectsSelfSignedCertificatesThenEnablingAllowsThemAndDisablingRejectsAgain() {
        assertFalse(DebugTls.enabled.value)
        val (server) = server()
        server.use {
            val client = OkHttpClient()
            val request = Request.Builder().url(server.url("/")).build()
            assertThrows(IOException::class.java) { client.newDebugTlsCall(request).execute() }
            DebugTls.setEnabled(true)
            server.enqueue(MockResponse().setBody("debug only"))
            client.newDebugTlsCall(request).execute().use { assertEquals("debug only", it.body!!.string()) }
            DebugTls.setEnabled(false)
            assertThrows(IOException::class.java) { client.newDebugTlsCall(request).execute() }
        }
    }

    @Test
    fun hostnameMismatchIsOnlyAcceptedDuringExplicitDebugSession() {
        val (server, certificate) = server("not-localhost.invalid")
        server.use {
            val trusted = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val client = OkHttpClient.Builder().sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager).build()
            val request = Request.Builder().url(server.url("/")).build()
            assertThrows(IOException::class.java) { client.newDebugTlsCall(request).execute() }
            DebugTls.setEnabled(true)
            server.enqueue(MockResponse())
            client.newDebugTlsCall(request).execute().close()
            DebugTls.setEnabled(false)
            assertThrows(IOException::class.java) { client.newDebugTlsCall(request).execute() }
        }
    }

    @Test
    fun secureModePreservesInjectedTrustAndInterceptors() {
        val (server, certificate) = server()
        server.use {
            val trusted = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val client = OkHttpClient.Builder()
                .sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager)
                .addNetworkInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().header("X-Test", "preserved").build())
                }.build()
            server.enqueue(MockResponse().setBody("secure"))
            client.newDebugTlsCall(Request.Builder().url(server.url("/")).build()).execute().use {
                assertEquals("secure", it.body!!.string())
            }
            assertEquals("preserved", server.takeRequest().getHeader("X-Test"))
        }
    }

    @Test
    fun oldDebugCallsCannotBeExecutedAfterDisablingOrReenabling() {
        val client = OkHttpClient()
        DebugTls.setEnabled(true)
        val staleCall = client.newDebugTlsCall(Request.Builder().url("https://localhost:1/").build())
        DebugTls.setEnabled(false)
        DebugTls.setEnabled(true)
        val error = assertThrows(IOException::class.java) { staleCall.execute() }
        assertTrue(error.message.orEmpty().contains("调试会话已结束"))
    }

    @Test
    fun urlConnectionDefaultsAreRestoredOnDisable() {
        val secureSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
        val secureHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        val (server) = server()
        server.use {
            DebugTls.setEnabled(true)
            server.enqueue(MockResponse().setBody("url connection"))
            val connection = server.url("/").toUrl().openConnection() as HttpsURLConnection
            try {
                DebugTls.configure(connection)
                assertEquals("url connection", connection.inputStream.bufferedReader().use { it.readText() })
            } finally {
                connection.disconnect()
            }
            DebugTls.setEnabled(false)
            assertSame(secureSocketFactory, HttpsURLConnection.getDefaultSSLSocketFactory())
            assertSame(secureHostnameVerifier, HttpsURLConnection.getDefaultHostnameVerifier())
            val rejected = server.url("/").toUrl().openConnection() as HttpsURLConnection
            try {
                DebugTls.configure(rejected)
                assertThrows(IOException::class.java) { rejected.inputStream }
            } finally {
                rejected.disconnect()
            }
        }
    }
}
