/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package dev.opengarden.core

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The few cryptographic pieces OpenGarden needs, all from the platform's own providers (the same
 * calls work on Android and on the Mac's Java runtime): SHA-256, HMAC, HKDF, AES-256-GCM, and
 * P-256 for key agreement and signatures (see [Identity]).
 */
object Crypto {
    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach(digest::update)
        return digest.digest()
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach(mac::update)
        return mac.doFinal()
    }

    /** HKDF-SHA256 (RFC 5869). */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * 32)
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArray(length)
        var block = ByteArray(0)
        var done = 0
        var counter = 1
        while (done < length) {
            block = hmac(prk, block, info, byteArrayOf(counter.toByte()))
            val take = minOf(block.size, length - done)
            block.copyInto(out, done, 0, take)
            done += take
            counter++
        }
        return out
    }

    /** A sub-key of [key] for one purpose, so no key is used for two things. */
    fun derive(key: ByteArray, purpose: String, length: Int = 32): ByteArray =
        hkdf(key, ByteArray(0), purpose.toByteArray(Charsets.UTF_8), length)

    /** A P-256 public key from its X.509 encoding. Throws if it isn't one. */
    fun ecPublic(encoded: ByteArray): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))

    /** The secret two ends share after each sends the other the public half of a fresh key pair (ECDH, P-256). */
    fun ecdh(mine: PrivateKey, theirs: ByteArray): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(mine)
        doPhase(ecPublic(theirs), true)
        generateSecret()
    }

    private const val TAG_BITS = 128

    /** AES-256-GCM with the frame counter as the nonce: 4 zero bytes, then the counter, big endian. */
    fun seal(key: ByteArray, counter: Long, plain: ByteArray): ByteArray = gcm(Cipher.ENCRYPT_MODE, key, counter, plain)

    /** Throws if [sealed] was not made with this key and counter. */
    fun open(key: ByteArray, counter: Long, sealed: ByteArray): ByteArray = gcm(Cipher.DECRYPT_MODE, key, counter, sealed)

    private fun gcm(mode: Int, key: ByteArray, counter: Long, data: ByteArray): ByteArray = frameCipher(mode, key, counter).doFinal(data)

    /**
     * The AES-256-GCM cipher [seal] and [open] use, for a caller that seals a frame in parts (a
     * live session's header and then its picture, so a large picture isn't copied first).
     * [mode] is [Cipher.ENCRYPT_MODE] or [Cipher.DECRYPT_MODE].
     */
    fun frameCipher(mode: Int, key: ByteArray, counter: Long): Cipher {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        return cipher
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd number of hex digits" }
    return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

fun ByteArray.toBase64Url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

fun String.base64UrlToBytes(): ByteArray = Base64.getUrlDecoder().decode(this)
