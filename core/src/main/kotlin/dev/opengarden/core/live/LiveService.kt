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

package dev.opengarden.core.live

import dev.opengarden.core.Member
import java.io.Closeable
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * Live sessions on the garden's links, channel [CHANNEL]: tells every member what this device can
 * send and show ([Offer]), asks a device for a session and grants one, and ends them. The picture
 * and sound never come here: they go over each session's own [LiveChannel], which [host] opens.
 *
 * A device with no [host] (an app built without live sessions) still says it sends and shows
 * nothing, so others know not to ask. The messages are in docs/PROTOCOL.md, "Live sessions".
 *
 * ```
 * val live = LiveService(member, host, File(folder, "live"))
 * member.add(live)
 * ```
 *
 * CONTRACT: the bodies below are the core-live piece's to write; the signatures are fixed.
 */
class LiveService(
    private val member: Member,
    private val host: LiveHost?,
    private val folder: File,
) : Member.Feature, Live, Closeable {

    override val channel: Int get() = CHANNEL

    override fun received(member: String, body: ByteArray) {
        TODO("core-live")
    }

    override fun linked(member: String) {
        TODO("core-live")
    }

    override fun unlinked(member: String) {
        TODO("core-live")
    }

    override fun offer(device: String): Offer? = TODO("core-live")

    override fun ownOffer(): Offer = TODO("core-live")

    override fun start(device: String, request: Request, output: Output): CompletableFuture<String> = TODO("core-live")

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable = TODO("core-live")

    override fun stop(session: String) {
        TODO("core-live")
    }

    override val sessions: List<Session> get() = TODO("core-live")

    override fun listen(listener: LiveListener): Closeable = TODO("core-live")

    override fun open(device: String, url: String, at: Double?): CompletableFuture<Unit> = TODO("core-live")

    override fun sharing(kind: Kind): Boolean = TODO("core-live")

    override fun share(kind: Kind, on: Boolean) {
        TODO("core-live")
    }

    override var separateAllowed: Boolean
        get() = TODO("core-live")
        set(value) {
            TODO("core-live")
        }

    /** The host's offer changed (a permission given, the helper set up): tells the garden. */
    fun offerChanged() {
        TODO("core-live")
    }

    /** A session ended at the host's end (the person closed the window, the encoder stopped). */
    fun ended(session: String, why: String?) {
        TODO("core-live")
    }

    override fun close() {
        TODO("core-live")
    }

    companion object {
        const val CHANNEL = 17
    }
}
