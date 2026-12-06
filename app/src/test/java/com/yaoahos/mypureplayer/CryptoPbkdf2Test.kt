package com.yaoahos.mypureplayer

import com.yaoahos.mypureplayer.data.Crypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Crypto.pbkdf2Sha256 的 JVM 单测。
 *
 * 该函数只用 javax.crypto.Mac，不碰 AndroidKeystore / android.util.Log，
 * 因此可以在普通 JVM 上直接跑。参考值由 Python hashlib.pbkdf2_hmac('sha256', ...) 生成。
 */
class CryptoPbkdf2Test {

    private fun utf8(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    @Test
    fun matchesReferenceVector() {
        // PBKDF2-HMAC-SHA256("password", "salt", 1, 32)
        val expected = "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b"
        assertArrayEquals(expected.hexToBytes(), Crypto.pbkdf2Sha256("password", utf8("salt"), 1, 32))
    }

    @Test
    fun matchesReferenceVectorWithTwoIterations() {
        // PBKDF2-HMAC-SHA256("password", "salt", 2, 32)
        val expected = "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43"
        assertArrayEquals(expected.hexToBytes(), Crypto.pbkdf2Sha256("password", utf8("salt"), 2, 32))
    }

    @Test
    fun sameInputProducesSameOutput() {
        val salt = utf8("mypureplayer-salt")
        val first = Crypto.pbkdf2Sha256("123456", salt, 1000)
        val second = Crypto.pbkdf2Sha256("123456", salt, 1000)
        assertArrayEquals(first, second)
    }

    @Test
    fun differentSaltProducesDifferentOutput() {
        val a = Crypto.pbkdf2Sha256("123456", utf8("salt-a"), 1000)
        val b = Crypto.pbkdf2Sha256("123456", utf8("salt-b"), 1000)
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun derivedKeyLengthMatchesRequest() {
        val salt = utf8("mypureplayer-salt")
        assertEquals(32, Crypto.pbkdf2Sha256("123456", salt, 100).size)
        assertEquals(16, Crypto.pbkdf2Sha256("123456", salt, 100, 16).size)
        // 跨 SHA-256 块：48 字节需要两块 T，验证多块拼接路径
        assertEquals(48, Crypto.pbkdf2Sha256("123456", salt, 100, 48).size)
    }
}

private fun String.hexToBytes(): ByteArray {
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        out[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return out
}
