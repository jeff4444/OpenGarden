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

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** The other end isn't in this garden, or isn't OpenGarden at all. */
open class NotInGardenException(message: String) : IOException(message)

/**
 * The other end answered with a garden key this device doesn't hold: it may be in this garden on
 * a key this device has moved on from, or in another garden altogether. Trying again offering an
 * older key may work (see [SecureChannel.link]).
 */
class OtherKeyException(message: String) : NotInGardenException(message)

/**
 * An encrypted, authenticated conversation between two members of a garden, over any pair of
 * byte streams: a Wi-Fi socket, a Bluetooth channel, a pipe in a test. It doesn't care which, so
 * the fallback from Wi-Fi to Bluetooth changes nothing above it. See docs/PROTOCOL.md.
 *
 * Both ends open with a short greeting in the clear (who they are, which garden key, a fresh
 * random number each), derive one key per direction from the garden key and both random numbers,
 * and then prove they hold the key by exchanging one sealed frame. After that every frame is
 * sealed with AES-256-GCM under a counter, so frames can't be read, changed, replayed or reordered.
 *
 * Between two devices that both have an [Identity] ([link]), that is followed by a key agreement
 * and each end's proof of its identity: the conversation is then between two particular devices,
 * and someone who recorded it while holding the garden key still can't read it.
 *
 * A frame belongs to a numbered channel: each feature (the device list, the clipboard, hand-off,
 * whatever comes next) has its own, so features share one conversation without knowing of each other.
 */
class SecureChannel private constructor(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private var sendKey: ByteArray,
    private var receiveKey: ByteArray,
    /** The device id the other end gave; proven to be a member, since it holds the garden key. */
    val peerId: String,
    /** The garden key this conversation was opened with. */
    val key: GardenKey,
    /** The random number the connecting end greeted with, as hex: the same at both ends, and different for every conversation. */
    internal val opening: String,
) : Closeable {
    private var sent = 0L
    private var received = 0L
    // A frame read while finding out whether the other end could prove an identity.
    private var pending: Frame? = null

    /**
     * The identity key the other end proved it holds (base64url, see [Identity.publicKey]), or
     * null if it runs an older app that has none. Always null for [open].
     */
    var peerIdentity: String? = null
        private set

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
        pending?.let {
            pending = null
            return it
        }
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

    /** From here on both directions use these keys, each counter starting again at zero. */
    @Synchronized
    private fun rekey(send: ByteArray, receive: ByteArray) {
        sendKey = send
        receiveKey = receive
        sent = 0
        received = 0
    }

    /** The 45 bytes each end says first, in the clear. */
    private class Greeting(val bytes: ByteArray) {
        val tag: ByteArray get() = bytes.copyOfRange(5, 13)
        val id: ByteArray get() = bytes.copyOfRange(13, 13 + ID)
        val nonce: ByteArray get() = bytes.copyOfRange(13 + ID, GREETING)
    }

    @Serializable
    private data class Hello(val v: Int, val e: String)

    @Serializable
    private data class Prove(val k: String, val s: String)

    companion object {
        const val VERSION = 1
        /** The largest frame body, 1 MiB; anything bigger is sent as several frames. */
        const val MAX_BODY = 1 shl 20
        /** Channel 0 belongs to the channel itself (the proof of the key). */
        const val CONTROL = 0
        /** Channel 6 carries who each end is and the garden's keys (see [GardenKeys]). */
        const val KEYS = 6
        /** On [KEYS]: the public half of a fresh key pair, for the key agreement. */
        internal const val HELLO: Byte = 1
        /** On [KEYS]: an identity key, and a signature with it over the whole opening. */
        internal const val PROVE: Byte = 2

        private val MAGIC = "OGDN".toByteArray(Charsets.US_ASCII)
        private const val TAG = 16
        private const val NONCE = 16
        private const val ID = 16
        private const val GREETING = 4 + 1 + 8 + ID + NONCE
        private val PROOF = "opengarden".toByteArray(Charsets.US_ASCII)
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Opens a channel over streams that are already connected. The side that made the
         * connection is the [initiator]. Returns once the other end has proven it holds the garden
         * key; throws [NotInGardenException] if it doesn't.
         *
         * Both ends speak at once and nobody proves an identity: this is for a conversation keyed by
         * a secret only its two ends hold (a join request's one-time key, the phone's helper).
         * Links between members use [link].
         */
        fun open(input: InputStream, output: OutputStream, garden: GardenKey, selfId: String, initiator: Boolean): SecureChannel {
            val din = DataInputStream(input)
            val dout = DataOutputStream(output)
            val mine = greeting(tag(garden), self(selfId))
            dout.write(mine.bytes)
            dout.flush()
            val theirs = readGreeting(din)
            if (!theirs.tag.contentEquals(mine.tag)) throw NotInGardenException("the other end is in a different garden")
            return keyed(din, dout, garden, mine, theirs, initiator)
        }

        /**
         * Opens a link between two members of a garden. [keys] are the garden keys this device
         * holds, the newest first. An [initiator] greets with [offer]'s; the end that answers picks
         * the same key if it holds it, and otherwise answers with its newest. So two members a key
         * apart still link, on the older key, and the one that is behind is handed the newer one
         * over the link (see [GardenKeys]). An initiator that doesn't hold the key it is answered
         * with gets [OtherKeyException], and may try again offering an older one.
         *
         * Then, if the other end runs this version: a P-256 key agreement mixed into the keys, and
         * each end's signature with its [Identity] over the whole opening. Returns with
         * [peerIdentity] set to what the other end proved, or null if it is an older app, which
         * says nothing of the kind; whether to keep such a link is for the caller to decide.
         */
        fun link(
            input: InputStream,
            output: OutputStream,
            keys: List<GardenKey>,
            offer: GardenKey,
            identity: Identity,
            selfId: String,
            initiator: Boolean,
        ): SecureChannel {
            val din = DataInputStream(input)
            val dout = DataOutputStream(output)
            val self = self(selfId)
            val key: GardenKey
            val mine: Greeting
            val theirs: Greeting
            if (initiator) {
                mine = greeting(tag(offer), self)
                dout.write(mine.bytes)
                dout.flush()
                theirs = readGreeting(din)
                key = (listOf(offer) + keys).firstOrNull { tag(it).contentEquals(theirs.tag) }
                    ?: throw OtherKeyException("the other end is on a garden key this device doesn't hold")
            } else {
                // The answering end hears the greeting first, so it can answer with the same key.
                // (An older app speaks first either way, which is fine: it has only one key.)
                theirs = readGreeting(din)
                key = keys.firstOrNull { tag(it).contentEquals(theirs.tag) } ?: offer
                mine = greeting(tag(key), self)
                dout.write(mine.bytes)
                dout.flush()
            }
            val channel = keyed(din, dout, key, mine, theirs, initiator)

            // Who are you? An older app ignores this channel and goes straight on to the device list.
            val ephemeral = Crypto.ecKeyPair()
            val myHalf = ephemeral.public.encoded
            channel.send(KEYS, message(HELLO, json.encodeToString(Hello(2, myHalf.toBase64Url()))))
            val first = channel.receive()
            val hello = read<Hello>(first, HELLO)
            if (hello == null) {
                channel.pending = first
                return channel
            }
            val theirHalf = runCatching { hello.e.base64UrlToBytes() }.getOrNull() ?: throw NotInGardenException("the other end's key agreement didn't work")
            val shared = try {
                Crypto.ecdh(ephemeral.private, theirHalf)
            } catch (e: Exception) {
                throw NotInGardenException("the other end's key agreement didn't work")
            }
            val (gi, gr) = if (initiator) mine.bytes to theirs.bytes else theirs.bytes to mine.bytes
            val (ei, er) = if (initiator) myHalf to theirHalf else theirHalf to myHalf
            val transcript = Crypto.sha256("opengarden v2 link".toByteArray(Charsets.US_ASCII), gi, gr, ei, er)
            val linkKey = key.derive("link")
            fun derive(direction: String) = Crypto.hkdf(shared + linkKey, transcript, "v2 $direction".toByteArray(Charsets.US_ASCII), 32)
            val i2r = derive("i2r")
            val r2i = derive("r2i")
            channel.rekey(send = if (initiator) i2r else r2i, receive = if (initiator) r2i else i2r)

            // Each end signs everything said so far, and which end it is, with its identity key.
            fun signed(role: String) = "opengarden v2 prove $role".toByteArray(Charsets.US_ASCII) + transcript
            val prove = Prove(identity.publicKey, identity.sign(signed(if (initiator) "i" else "r")).toBase64Url())
            channel.send(KEYS, message(PROVE, json.encodeToString(prove)))
            val theirProof = read<Prove>(channel.receive(), PROVE) ?: throw NotInGardenException("the other end didn't say who it is")
            val signature = runCatching { theirProof.s.base64UrlToBytes() }.getOrNull()
            if (signature == null || !Identity.verify(theirProof.k, signature, signed(if (initiator) "r" else "i"))) {
                throw NotInGardenException("the other end didn't prove who it is")
            }
            channel.peerIdentity = theirProof.k
            return channel
        }

        /** A message on [KEYS]: one byte saying what it is, then JSON. */
        internal fun message(type: Byte, text: String): ByteArray = byteArrayOf(type) + text.toByteArray(Charsets.UTF_8)

        private inline fun <reified T> read(frame: Frame, type: Byte): T? {
            if (frame.channel != KEYS || frame.body.firstOrNull() != type) return null
            return runCatching { json.decodeFromString<T>(frame.body.copyOfRange(1, frame.body.size).toString(Charsets.UTF_8)) }.getOrNull()
        }

        private fun self(selfId: String): ByteArray = selfId.hexToBytes().also { require(it.size == ID) { "a device id is $ID bytes" } }

        private fun tag(key: GardenKey): ByteArray = key.derive("link tag", 8)

        // Magic, version, which garden key, who, a fresh random number.
        private fun greeting(tag: ByteArray, self: ByteArray) =
            Greeting(MAGIC + byteArrayOf(VERSION.toByte()) + tag + self + Crypto.randomBytes(NONCE))

        private fun readGreeting(din: DataInputStream): Greeting {
            val bytes = ByteArray(GREETING)
            try {
                din.readFully(bytes, 0, MAGIC.size)
            } catch (e: EOFException) {
                throw NotInGardenException("the other end closed without a greeting")
            }
            if (!bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw NotInGardenException("the other end isn't OpenGarden")
            val version = din.readUnsignedByte()
            if (version != VERSION) throw IOException("the other end speaks version $version, this is $VERSION")
            bytes[MAGIC.size] = version.toByte()
            din.readFully(bytes, MAGIC.size + 1, GREETING - MAGIC.size - 1)
            return Greeting(bytes)
        }

        /** One key per direction, fresh for this conversation; then each end proves it holds [key]. */
        private fun keyed(din: DataInputStream, dout: DataOutputStream, key: GardenKey, mine: Greeting, theirs: Greeting, initiator: Boolean): SecureChannel {
            val (initiatorId, responderId) = if (initiator) mine.id to theirs.id else theirs.id to mine.id
            val salt = if (initiator) mine.nonce + theirs.nonce else theirs.nonce + mine.nonce
            val linkKey = key.derive("link")
            fun derive(direction: String) = Crypto.hkdf(linkKey, salt, direction.toByteArray(Charsets.US_ASCII) + initiatorId + responderId, 32)
            val initiatorToResponder = derive("i2r")
            val responderToInitiator = derive("r2i")
            val channel = SecureChannel(
                din, dout,
                sendKey = if (initiator) initiatorToResponder else responderToInitiator,
                receiveKey = if (initiator) responderToInitiator else initiatorToResponder,
                peerId = theirs.id.toHex(),
                key = key,
                opening = (if (initiator) mine.nonce else theirs.nonce).toHex(),
            )

            // Proof: each end seals a known word. Only a holder of the key can.
            channel.send(CONTROL, PROOF)
            val proof = channel.receive()
            if (proof.channel != CONTROL || !proof.body.contentEquals(PROOF)) throw NotInGardenException("the other end didn't prove it holds the key")
            return channel
        }
    }
}
