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
import java.io.File

/**
 * Pictures of devices, passed round the garden. A Mac knows what it looks like (macOS has a
 * picture of every model) and a phone doesn't know what a Mac looks like, so each member offers
 * the pictures it holds, its own and those it was given, and takes the ones it lacks. They are
 * kept in [folder], one PNG per device, named by the device's id.
 *
 * On channel [CHANNEL], one byte says what a message is: HAVE, a list of `{d: device, h: hash}`;
 * WANT `{d}`; or PIC, the device id's length and bytes, then the PNG.
 */
class PictureShare(private val member: Member, private val folder: File) : Member.Feature {

    override val channel: Int get() = CHANNEL

    /** Called when a device's picture arrives or changes. */
    @Volatile var onPicture: (device: String) -> Unit = {}

    @Serializable private data class Have(val d: String, val h: String)
    @Serializable private data class Want(val d: String)

    init {
        folder.mkdirs()
    }

    /** The picture of [device], if this member holds one. */
    fun file(device: String): File? = fileFor(device)?.takeIf { it.length() > 0 }

    /** Gives this device its own picture (a PNG), and offers it to everyone linked. */
    fun own(png: ByteArray) {
        val self = member.state.selfId.takeIf { it.isNotEmpty() } ?: return
        if (!looksRight(png)) return
        val file = fileFor(self) ?: return
        if (file.exists() && file.readBytes().contentEquals(png)) return
        file.writeBytes(png)
        onPicture(self)
        member.sendAll(CHANNEL, have())
    }

    // What each linked member holds. Only touched on the thread features are called on.
    private val offers = HashMap<String, List<Have>>()

    override fun linked(member: String) {
        this.member.send(member, CHANNEL, have())
    }

    override fun unlinked(member: String) {
        offers -= member
    }

    /** A device that has just joined learns who is in the garden a moment after it is offered their pictures. */
    override fun devicesChanged() {
        for (member in offers.keys.toList()) ask(member)
        // A device taken out of the garden takes its picture with it.
        val devices = member.state.devices.map { it.id }
        if (devices.isNotEmpty()) for (file in folder.listFiles().orEmpty()) {
            if (file.name.endsWith(".png") && file.name.removeSuffix(".png") !in devices) file.delete()
        }
    }

    /** Asks [member] for the pictures it holds that this device lacks, or holds an older copy of. */
    private fun ask(member: String) {
        for (offered in offers[member].orEmpty()) {
            if (!known(offered.d) || offered.d == this.member.state.selfId) continue
            if (file(offered.d)?.let { hash(it.readBytes()) } != offered.h) {
                this.member.send(member, CHANNEL, byteArrayOf(WANT.toByte()) + json.encodeToString(Want(offered.d)).toByteArray(Charsets.UTF_8))
            }
        }
    }

    override fun received(member: String, body: ByteArray) {
        if (body.isEmpty()) return
        val rest = body.copyOfRange(1, body.size)
        runCatching {
            when (body[0].toInt()) {
                HAVE -> {
                    offers[member] = json.decodeFromString<List<Have>>(rest.toString(Charsets.UTF_8)).take(MAX_OFFERED)
                    ask(member)
                }
                WANT -> {
                    val device = json.decodeFromString<Want>(rest.toString(Charsets.UTF_8)).d
                    val png = file(device)?.readBytes() ?: return
                    val id = device.toByteArray(Charsets.UTF_8)
                    this.member.send(member, CHANNEL, byteArrayOf(PIC.toByte(), id.size.toByte()) + id + png)
                }
                PIC -> {
                    val idLength = rest[0].toInt() and 0xFF
                    val device = rest.copyOfRange(1, 1 + idLength).toString(Charsets.UTF_8)
                    val png = rest.copyOfRange(1 + idLength, rest.size)
                    val file = fileFor(device) ?: return
                    // Nobody draws a device better than it draws itself.
                    if (!known(device) || device == this.member.state.selfId || !looksRight(png)) return
                    if (file.exists() && file.readBytes().contentEquals(png)) return
                    file.writeBytes(png)
                    onPicture(device)
                    // Whoever else is linked may lack it too.
                    this.member.sendAll(CHANNEL, have())
                }
            }
        }
    }

    private fun have(): ByteArray {
        val held = folder.listFiles().orEmpty().filter { it.name.endsWith(".png") && it.length() > 0 }.map { Have(it.name.removeSuffix(".png"), hash(it.readBytes())) }
        return byteArrayOf(HAVE.toByte()) + json.encodeToString(held).toByteArray(Charsets.UTF_8)
    }

    /** Only devices in the garden have pictures here, and an id is never a path. */
    private fun known(device: String) = member.state.devices.any { it.id == device }
    private fun fileFor(device: String): File? = device.takeIf { id -> id.isNotEmpty() && id.all { it.isLetterOrDigit() || it == ':' } }?.let { File(folder, "$it.png") }
    // A PNG no larger than a device's picture needs to be: never one that says it is huge (security #22).
    private fun looksRight(png: ByteArray) = png.size in 9..MAX_BYTES && png.copyOfRange(0, 8).contentEquals(PNG) &&
        dev.opengarden.core.pages.PictureLimits.pngSize(png)?.let { (w, h) -> w in 1..MAX_SIDE && h in 1..MAX_SIDE } == true
    private fun hash(bytes: ByteArray) = Crypto.sha256(bytes).toHex().take(16)

    companion object {
        const val CHANNEL = 5
        /** A picture is small: it is shown at the size of a thumb. */
        const val MAX_BYTES = 512 * 1024
        /** Nor larger than this a side. */
        const val MAX_SIDE = 2048
        private const val MAX_OFFERED = 64
        private const val HAVE = 1
        private const val WANT = 2
        private const val PIC = 3
        private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val json = Json { ignoreUnknownKeys = true }
    }
}
