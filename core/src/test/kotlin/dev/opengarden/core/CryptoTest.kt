package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CryptoTest {
    @Test
    fun hkdfMatchesRfc5869Case1() {
        val ikm = "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b".hexToBytes()
        val salt = "000102030405060708090a0b0c".hexToBytes()
        val info = "f0f1f2f3f4f5f6f7f8f9".hexToBytes()
        val okm = Crypto.hkdf(ikm, salt, info, 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.toHex())
    }

    @Test
    fun hkdfWithoutSaltMatchesRfc5869Case3() {
        val ikm = "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b".hexToBytes()
        val okm = Crypto.hkdf(ikm, ByteArray(0), ByteArray(0), 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm.toHex())
    }

    @Test
    fun sealedDataOpensOnlyWithTheSameKeyAndCounter() {
        val key = Crypto.randomBytes(32)
        val sealed = Crypto.seal(key, 7, "hello".toByteArray())
        assertContentEquals("hello".toByteArray(), Crypto.open(key, 7, sealed))
        assertFailsWith<Exception> { Crypto.open(key, 8, sealed) }
        assertFailsWith<Exception> { Crypto.open(Crypto.randomBytes(32), 7, sealed) }
        sealed[0] = (sealed[0].toInt() xor 1).toByte()
        assertFailsWith<Exception> { Crypto.open(key, 7, sealed) }
    }

    @Test
    fun hexAndBase64RoundTrip() {
        val bytes = Crypto.randomBytes(33)
        assertContentEquals(bytes, bytes.toHex().hexToBytes())
        assertContentEquals(bytes, bytes.toBase64Url().base64UrlToBytes())
    }
}
