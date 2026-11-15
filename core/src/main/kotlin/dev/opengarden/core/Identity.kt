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

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * One device's own key, made once on that device when it joins (or when an older garden is first
 * opened by this version) and never handed to anyone. Its public half is in the device's record
 * (detail [DETAIL]) and in the member list of every garden key made since (see [GardenKeys]).
 *
 * The garden key says "this is one of the garden's devices"; anyone who has ever held it can say
 * that, including a device taken out since. The identity key says *which* device: every link
 * proves it, so a device can't speak as another, and a removed one can't speak as anybody.
 *
 * It is an EC P-256 key with ECDSA signatures, from the platform's own providers: the same calls
 * work on Android and on the desktop's Java runtime.
 */
class Identity private constructor(private val keys: KeyPair) {

    /** The public half, base64url of its X.509 encoding: what other devices check signatures with. */
    val publicKey: String = keys.public.encoded.toBase64Url()

    fun sign(message: ByteArray): ByteArray = Signature.getInstance(SIGNATURE).run {
        initSign(keys.private)
        update(message)
        sign()
    }

    /** Both halves, for this device's own garden file only. */
    fun export(): String = keys.private.encoded.toBase64Url() + "." + publicKey

    override fun toString() = "Identity(${publicKey.takeLast(8)})"

    companion object {
        /** The device record detail that holds a device's public identity key. */
        const val DETAIL = "identity"
        private const val SIGNATURE = "SHA256withECDSA"

        fun create(): Identity = Identity(Crypto.ecKeyPair())

        /** Reads what [export] wrote, or null if it isn't one. */
        fun load(text: String): Identity? = runCatching {
            val (private, public) = text.split('.').also { require(it.size == 2) }
            val factory = KeyFactory.getInstance("EC")
            val pair = KeyPair(
                factory.generatePublic(X509EncodedKeySpec(public.base64UrlToBytes())),
                factory.generatePrivate(PKCS8EncodedKeySpec(private.base64UrlToBytes())),
            )
            Identity(pair)
        }.getOrNull()

        /** Whether [signature] over [message] was made with the private half of [publicKey]. */
        fun verify(publicKey: String, signature: ByteArray, message: ByteArray): Boolean = runCatching {
            Signature.getInstance(SIGNATURE).run {
                initVerify(Crypto.ecPublic(publicKey.base64UrlToBytes()))
                update(message)
                verify(signature)
            }
        }.getOrDefault(false)
    }
}

/** A fresh P-256 key pair: an [Identity], or the throwaway half of a link's key agreement. */
internal fun Crypto.ecKeyPair(): KeyPair =
    KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
