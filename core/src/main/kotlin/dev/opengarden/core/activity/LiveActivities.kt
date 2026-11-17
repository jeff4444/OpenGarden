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

package dev.opengarden.core.activity

import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.Session
import java.io.Closeable

/**
 * Puts what this device sends to another into [activities] while it lasts: its screen shown
 * there (and used from there, when the session takes input), its sound played there, its camera
 * used. Stop ends the session. What this device watches is the person's own doing here, and isn't
 * shown.
 *
 * [here] is how this device calls itself in a sentence: "this phone", "this Mac", "this PC".
 */
fun Activities.follow(live: Live, here: String, name: (String) -> String?): Closeable {
    val shown = HashSet<String>()
    fun update(sessions: List<Session>) {
        val sending = sessions.filter { it.sending }
        synchronized(shown) {
            for (session in sending) {
                val device = name(session.peer) ?: "Another device"
                val key = "live:${session.id}"
                val activity = when {
                    session.kind == Kind.CAMERA ->
                        Activity(key, session.peer, device, Doing.CAMERA, ActivityWords.camera(device, here), null, ongoing = true, stoppable = true, at = session.since)
                    session.kind == Kind.APP && session.request.video == null ->
                        Activity(key, session.peer, device, Doing.SOUND, ActivityWords.playing(device), "Its sound is quiet here", ongoing = true, stoppable = true, at = session.since)
                    else -> {
                        val control = session.request.control
                        Activity(key, session.peer, device, if (control) Doing.CONTROL else Doing.SCREEN, ActivityWords.showing(device, here, control), null, ongoing = true, stoppable = true, at = session.since)
                    }
                }
                if (activity != current.firstOrNull { it.key == key }) show(activity) { live.stop(session.id) }
                shown += key
            }
            val still = sending.map { "live:${it.id}" }.toSet()
            for (key in shown.toList()) if (key !in still) {
                shown -= key
                gone(key)
            }
        }
    }
    update(live.sessions)
    return live.listen(object : LiveListener {
        override fun sessionsChanged(sessions: List<Session>) = update(sessions)
    })
}
