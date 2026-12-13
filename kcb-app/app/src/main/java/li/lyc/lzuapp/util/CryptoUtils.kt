package li.lyc.lzuapp.util

import java.security.MessageDigest

private val HEX_CHARS = "0123456789abcdef".toCharArray()

/** 字节数组转小写十六进制字符串（无分配临时 format 对象）。 */
fun ByteArray.toHexString(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[v ushr 4]
        out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(out)
}

/** 十六进制字符串解码为字节数组。 */
fun String.fromHexString(): ByteArray {
    require(length % 2 == 0) { "Hex string length must be even" }
    val result = ByteArray(length / 2)
    for (i in result.indices) {
        result[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return result
}

private fun digestHex(algorithm: String, bytes: ByteArray): String =
    MessageDigest.getInstance(algorithm).digest(bytes).toHexString()

fun md5Hex(input: String): String = digestHex("MD5", input.toByteArray(Charsets.UTF_8))

fun sha1Hex(input: String): String = digestHex("SHA-1", input.toByteArray(Charsets.UTF_8))

fun sha256Hex(bytes: ByteArray): String = digestHex("SHA-256", bytes)

fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))
