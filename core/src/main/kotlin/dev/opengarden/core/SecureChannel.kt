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

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** The other end isn't in this garden, or isn't OpenGarden at all. */
class NotInGardenException(message: String) : IOException(message)

/**
 * An encrypted, authenticated conversation between two members of a garden, over any pair of
 * byte streams: a Wi-Fi socket, a Bluetooth channel, a pipe in a test. It doesn't care which, so
 * the fallback from Wi-Fi to Bluetooth changes nothing above it. See docs/PROTOCOL.md.
 *
 * Both ends open with a short greeting in the clear (who they are, which garden, a fresh random
 * number each), derive one key per direction from the garden key and both random numbers, and
 * then prove they hold the key by exchanging one sealed frame. After that every frame is sealed
 * with AES-256-GCM under a counter, so frames can't be read, changed, replayed or reordered.
 *
 * A frame belongs to a numbered channel: each feature (the device list, the clipboard, hand-off,
 * whatever comes next) has its own, so features share one conversation without knowing of each other.
 */
class SecureChannel private constructor(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    /** The device id the other end gave; proven to be a member, since it holds the garden key. */
    val peerId: String,
) : Closeable {
    private var sent = 0L
    private var received = 0L

    data class Frame(val channel: Int, val body: ByteArray)

    /** Sends one frame. Safe to call from several threads. */
    @Synchronized
    fun send(channel: Int, body: ByteArray) {
        require(channel in 0..0xFFFF) { "channel out of range" }
        require(body.size <= MAX_BODY) { "frame too large: ${body.size} bytes" }
        val plain = ByteBuffer.allocate(2 + body.size).putShort(channel.toShort()).put(body).array()
        val sealed = Crypto.seal(sendKey, sent++, plain)
        output.writeInt(sealed.size)
        output.write(sealed)
        output.flush()
    }

    /** Waits for the next frame. Throws when the other end closes or sends anything not sealed with our keys. */
    fun receive(): Frame {
        val length = input.readInt()
        if (length < 2 + TAG || length > MAX_BODY + 2 + TAG) throw IOException("bad frame length $length")
        val sealed = ByteArray(length)
        input.readFully(sealed)
        val plain = try {
            Crypto.open(receiveKey, received++, sealed)
        } catch (e: Exception) {
            throw NotInGardenException("a frame didn't open with this garden's key")
        }
        val channel = ByteBuffer.wrap(plain, 0, 2).short.toInt() and 0xFFFF
        return Frame(channel, plain.copyOfRange(2, plain.size))
    }

    override fun close() {
        runCatching { output.close() }
        runCatching { input.close() }
    }

    companion object {
        const val VERSION = 1
        /** The largest frame body, 1 MiB; anything bigger is sent as several frames. */
        const val MAX_BODY = 1 shl 20
        /** Channel 0 belongs to the channel itself (the proof of the key). */
        const val CONTROL = 0

        private val MAGIC = "OGDN".toByteArray(Charsets.US_ASCII)
        private const val TAG = 16
        private const val NONCE = 16
        private const val ID = 16
        private val PROOF = "opengarden".toByteArray(Charsets.US_ASCII)

        /**
         * Opens a channel over streams that are already connected. The side that made the
         * connection is the [initiator]. Returns once the other end has proven it holds the garden
         * key; throws [NotInGardenException] if it doesn't.
         */
        fun open(input: InputStream, output: OutputStream, garden: GardenKey, selfId: String, initiator: Boolean): SecureChannel {
            val din = DataInputStream(input)
            val dout = DataOutputStream(output)
            val self = selfId.hexToBytes()
            require(self.size == ID) { "a device id is $ID bytes" }
            val gardenTag = garden.derive("link tag", 8)
            val myNonce = Crypto.randomBytes(NONCE)

            // Greeting, in the clear: magic, version, which garden, who, a fresh random number.
            dout.write(MAGIC)
            dout.writeByte(VERSION)
            dout.write(gardenTag)
            dout.write(self)
            dout.write(myNonce)
            dout.flush()

            val magic = ByteArray(MAGIC.size)
            try {
                din.readFully(magic)
            } catch (e: EOFException) {
                throw NotInGardenException("the other end closed without a greeting")
            }
            if (!magic.contentEquals(MAGIC)) throw NotInGardenException("the other end isn't OpenGarden")
            val version = din.readUnsignedByte()
            if (version != VERSION) throw IOException("the other end speaks version $version, this is $VERSION")
            val theirTag = ByteArray(gardenTag.size).also(din::readFully)
            val theirId = ByteArray(ID).also(din::readFully)
            val theirNonce = ByteArray(NONCE).also(din::readFully)
            if (!theirTag.contentEquals(gardenTag)) throw NotInGardenException("the other end is in a different garden")

            // One key per direction, fresh for this conversation.
            val (initiatorId, responderId) = if (initiator) self to theirId else theirId to self
            val salt = if (initiator) myNonce + theirNonce else theirNonce + myNonce
            val linkKey = garden.derive("link")
            fun key(direction: String) = Crypto.hkdf(linkKey, salt, direction.toByteArray(Charsets.US_ASCII) + initiatorId + responderId, 32)
            val initiatorToResponder = key("i2r")
            val responderToInitiator = key("r2i")
            val channel = SecureChannel(
                din, dout,
                sendKey = if (initiator) initiatorToResponder else responderToInitiator,
                receiveKey = if (initiator) responderToInitiator else initiatorToResponder,
                peerId = theirId.toHex(),
            )

            // Proof: each end seals a known word. Only a holder of the garden key can.
            channel.send(CONTROL, PROOF)
            val proof = channel.receive()
            if (proof.channel != CONTROL || !proof.body.contentEquals(PROOF)) throw NotInGardenException("the other end didn't prove it holds the key")
            return channel
        }
    }
}
