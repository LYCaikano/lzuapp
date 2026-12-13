package li.lyc.lzuapp.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import li.lyc.lzuapp.data.AuthStore
import li.lyc.lzuapp.data.EnvelopeCodec
import li.lyc.lzuapp.data.api.SrunPortal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AppUtilsAndCryptoTest {

    @Test
    fun hexRoundTripAndDigestsMatchStandardVectors() {
        val sample = byteArrayOf(0x00, 0x0f, 0x10, 0x7f, 0x80.toByte(), 0xff.toByte())
        val hex = sample.toHexString()
        assertEquals("000f107f80ff", hex)
        assertArrayEquals(sample, hex.fromHexString())
        assertThrows(IllegalArgumentException::class.java) { "abc".fromHexString() }

        assertEquals("900150983cd24fb0d6963f7d28e17f72", md5Hex("abc"))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", sha1Hex("abc"))
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc"),
        )
    }

    @Test
    fun lzuCryptoAesRoundTripStillMatches() {
        val plain = "test-lzu-payload-2026"
        val enc = LzuCrypto.encryptToHex(plain)
        assertEquals(plain, LzuCrypto.decryptHex(enc))
    }

    @Test
    fun srunCustomBase64MatchesStdToAlphaTranslationForAllPaddingCases() {
        val std = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val alpha = "LVoJPiCN2R8G90yg+hmFHuacZ1OWMnrsSTXkYpUq/3dlbfKwv6xztjI7DeBE45QA"
        val cases = listOf(
            ByteArray(0),
            byteArrayOf(0x00),
            byteArrayOf(0xFF.toByte()),
            byteArrayOf(0x12, 0x34),
            byteArrayOf(0x12, 0x34, 0x56),
            byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
            "hello-srun-portal-xxtea!".toByteArray(Charsets.UTF_8),
            SrunPortal.SrunCrypto.xxteaEncode("""{"username":"u","password":"p"}""", "token123"),
        )
        for (raw in cases) {
            val expected = Base64.getEncoder().encodeToString(raw).map { ch ->
                val idx = std.indexOf(ch)
                if (idx >= 0) alpha[idx] else ch
            }.joinToString("")
            assertEquals(expected, SrunPortal.SrunCrypto.b64Custom(raw))
        }
    }

    @Test
    fun weekAndCsvHelpersParseAndNormalizeReliably() {
        assertEquals(setOf(1, 3, 12), parseWeekSet(",12, 1,3,12,abc,,"))
        assertEquals("1,3,12", normalizeWeekString(",12,1,3,12,"))
        assertEquals(emptySet<Int>(), parseWeekSet(null))
        assertEquals("", normalizeWeekString(""))

        assertEquals(listOf("a", "b", "c"), parseCsvList("a,,b,c,"))
        assertEquals(setOf("a", "b"), parseCsvSet("a,b,a,"))
    }

    @Test
    fun jsonExtensionsHandleMissingAndNullValues() {
        val obj = Json.parseToJsonElement(
            """{"s":"ok","empty":"","nullVal":null,"num":42,"numStr":"17","bad":"x"}""",
        ) as JsonObject
        assertEquals("ok", obj.str("s"))
        assertEquals("", obj.str("missing"))
        assertEquals("", obj.str("nullVal"))
        assertEquals("ok", obj.strOrNull("s"))
        assertNull(obj.strOrNull("nullVal"))
        assertNull(obj.strOrNull("missing"))
        assertEquals(42, obj.intOrZero("num"))
        assertEquals(17, obj.intOrZero("numStr"))
        assertEquals(0, obj.intOrZero("bad"))
        assertNull(obj.intOrNull("bad"))
    }

    @Test
    fun actionCooldownHonorsIntervalAndReset() {
        var clock = 1000L
        val cooldown = ActionCooldown(intervalMs = 500L, now = { clock })
        assertTrue(cooldown.tryAcquire())
        clock = 1200L
        assertFalse(cooldown.tryAcquire())
        clock = 1500L
        assertTrue(cooldown.tryAcquire())
        clock = 1600L
        cooldown.reset()
        assertTrue(cooldown.tryAcquire())
    }

    @Test
    fun runSuspendCatchingPropagatesCancellationAndWrapsRegularErrors() = runTest {
        val ok = runSuspendCatching { 123 }
        assertEquals(123, ok.getOrNull())

        val err = runSuspendCatching<Int> { throw IllegalStateException("boom") }
        assertTrue(err.isFailure)
        assertEquals("boom", err.exceptionOrNull()?.message)

        var cancelled = false
        try {
            runSuspendCatching<Unit> { throw CancellationException("stop") }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun authStateAndNetAccountRedactSecretsInToString() {
        val state = AuthStore.AuthState(
            username = "320220900001",
            password = "SuperSecretPassword!",
            loginToken = "LT-secret-token",
            gatewayToken = "GW-secret-token",
            accessToken = "AT-secret-token",
            etToken = "ET-secret-token",
            jwqeToken = "JWQE-secret-token",
            yktAccNum = "123456",
            yktCardAccNum = "654321",
            amapApiKey = "amap-secret-key",
        )
        val stateStr = state.toString()
        assertFalse(stateStr.contains("SuperSecretPassword!"))
        assertFalse(stateStr.contains("LT-secret-token"))
        assertFalse(stateStr.contains("GW-secret-token"))
        assertFalse(stateStr.contains("AT-secret-token"))
        assertFalse(stateStr.contains("ET-secret-token"))
        assertFalse(stateStr.contains("JWQE-secret-token"))
        assertFalse(stateStr.contains("123456"))
        assertFalse(stateStr.contains("654321"))
        assertFalse(stateStr.contains("amap-secret-key"))
        assertTrue(stateStr.contains("isLoggedIn=true"))

        val account = AuthStore.NetAccount(username = "campus_user", password = "WifiSecretPassword!")
        val accStr = account.toString()
        assertFalse(accStr.contains("WifiSecretPassword!"))
        assertTrue(accStr.contains("campus_user"))
    }

    @Test
    fun envelopeCodecEncryptsWithRandomIvAndRejectsTampering() {
        val dek = EnvelopeCodec.generateDek()
        assertEquals(32, dek.encoded.size)
        val plain = "secret-token-你好-2026".toByteArray(Charsets.UTF_8)
        val ct1 = EnvelopeCodec.encrypt(plain, dek)
        val ct2 = EnvelopeCodec.encrypt(plain, dek)
        assertFalse(ct1.contentEquals(ct2))
        assertArrayEquals(plain, EnvelopeCodec.decrypt(ct1, dek))
        assertArrayEquals(plain, EnvelopeCodec.decrypt(ct2, dek))

        val tampered = ct1.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x01).toByte()
        assertThrows(javax.crypto.AEADBadTagException::class.java) {
            EnvelopeCodec.decrypt(tampered, dek)
        }
    }
}
