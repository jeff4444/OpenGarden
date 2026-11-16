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

package dev.opengarden.app.live

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.SystemClock
import dev.opengarden.app.pages.PagesListener

/**
 * What is playing on this phone, read the way the device pages read it: Android's media sessions,
 * which an app may see only while it holds Notification access (the same listener as the
 * Notifications page). Without that access every answer here is null and nothing breaks: the tile
 * just doesn't name the app, and a link opens on the Mac from the start.
 */
internal object Playing {

    fun allowed(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(listener(context))

    private fun listener(context: Context) = ComponentName(context, PagesListener::class.java)

    private fun sessions(context: Context): List<MediaController> {
        if (!allowed(context)) return emptyList()
        return runCatching { context.getSystemService(MediaSessionManager::class.java).getActiveSessions(listener(context)) }.getOrNull().orEmpty()
    }

    private fun MediaController.playing(): Boolean =
        playbackState?.state.let { it == PlaybackState.STATE_PLAYING || it == PlaybackState.STATE_BUFFERING }

    /** The session playing now; [from] first, if that app has one playing (the app that shared a link). */
    fun now(context: Context, from: String? = null): MediaController? {
        val all = sessions(context).filter { it.packageName != context.packageName }
        return all.firstOrNull { it.packageName == from && it.playing() } ?: all.firstOrNull { it.playing() }
    }

    /** The app playing now, if one is. */
    fun app(context: Context): String? = now(context)?.packageName

    /** An app's name as the launcher shows it. */
    fun label(context: Context, app: String?): String? = app?.let {
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString()
        }.getOrNull()
    }

    /** Where [controller] is up to, in seconds, counting the time since it last said. */
    fun position(controller: MediaController): Double? {
        val state = controller.playbackState ?: return null
        if (state.position < 0) return null
        var at = state.position
        if (state.state == PlaybackState.STATE_PLAYING && state.lastPositionUpdateTime > 0) {
            at += ((SystemClock.elapsedRealtime() - state.lastPositionUpdateTime) * state.playbackSpeed).toLong()
        }
        return at / 1000.0
    }

    /** Whether [url] is a YouTube video's, which takes its starting point as `t=`. */
    fun youtube(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
    }

    /** [url] starting [at] seconds in, for the sites that say so in the address (YouTube's `t=`). */
    fun at(url: String, at: Double?): String {
        if (at == null || at < 1 || !youtube(url)) return url
        val uri = Uri.parse(url)
        val kept = uri.queryParameterNames.filter { it != "t" && it != "start" }
        val builder = uri.buildUpon().clearQuery()
        for (name in kept) for (value in uri.getQueryParameters(name)) builder.appendQueryParameter(name, value)
        builder.appendQueryParameter("t", "${at.toLong()}s")
        return builder.build().toString()
    }
}
