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

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.opengarden.app.GardenSurface
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.live.Kind
import dev.opengarden.ui.Card
import dev.opengarden.ui.DeviceRow
import dev.opengarden.ui.Hairline
import dev.opengarden.ui.Icons
import dev.opengarden.ui.Lines
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.RoundButton
import dev.opengarden.ui.Say
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.presentation.activities.MainActivity
import kotlin.concurrent.thread

/**
 * The Quick Settings tile "Play on Jeff's MacBook Pro" (drawing Phone-Play-On-Mac): what is
 * playing goes to the Mac, sound only, and goes quiet here; tapped again, it comes back. It goes
 * to the Mac that last showed this phone, or, if that one isn't here, the Mac linked most
 * recently; long-pressing it chooses another. Its second line says what plays.
 */
class PlayOnTile : TileService() {

    override fun onStartListening() = show()

    override fun onClick() {
        val live = PhoneLive.of(this)
        val playing = live.playingOn()
        if (playing != null) {
            thread { live.stop(playing.session) }
            return
        }
        if (Kind.APP !in live.offer().sends) {
            // The helper isn't there: OpenGarden says how to set it up.
            open(Intent(this, MainActivity::class.java))
            return
        }
        val target = live.target(Kind.APP)
        if (target == null) {
            open(PlayOnChoice.intent(this))
            return
        }
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            subtitle = "Starting…"
            updateTile()
        }
        live.playOn(target.id).whenComplete { _, error ->
            if (error != null) {
                Log.i(TAG, "play on: ${error.javaClass.simpleName}")
                android.os.Handler(mainLooper).post {
                    Toast.makeText(this, (error.cause ?: error).message ?: "Couldn’t play on ${target.name}.", Toast.LENGTH_LONG).show()
                    show()
                }
            }
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun show() {
        val tile = qsTile ?: return
        val live = PhoneLive.of(this)
        val playing = live.playingOn()
        val words = words(this, live)
        tile.label = words.first
        tile.subtitle = words.second
        tile.state = when {
            playing != null -> Tile.STATE_ACTIVE
            live.computers().isEmpty() -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }

    companion object {
        private const val TAG = "OpenGarden"

        /** The tile's two lines now. */
        fun words(context: Context, live: PhoneLive): Pair<String, String> {
            val playing = live.playingOn()
            if (playing != null) {
                val app = Playing.label(context, playing.request.app) ?: "Sound"
                return "Play on ${live.deviceName(playing.watcher)}" to "$app · sound only"
            }
            val target = live.target(Kind.APP)
            val title = "Play on ${target?.name ?: "Mac"}"
            return title to when {
                live.computers().isEmpty() -> "No Mac nearby"
                Kind.APP !in live.offer().sends -> "Needs the helper"
                target == null -> "Choose a Mac"
                else -> Playing.label(context, Playing.app(context))?.let { "$it · sound only" } ?: "Sound only"
            }
        }

        /** Asks Android to show the tile afresh (it calls back only while Quick Settings is open). */
        fun refresh(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, PlayOnTile::class.java)) }
        }
    }
}

/**
 * Where Play on goes, chosen: what long-pressing the tile opens, and what a tap opens when no Mac
 * has been chosen yet. Only Macs and PCs that are here and can play an app's sound are listed.
 */
class PlayOnChoice : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val live = PhoneLive.of(this)
        setContent {
            GardenSurface {
                Chooser(
                    title = "Play on",
                    what = Playing.label(this, Playing.app(this))?.let { "$it, sound only" } ?: "What’s playing, sound only",
                    devices = { live.computers(Kind.APP) },
                    none = if (live.computers().isEmpty()) "No Mac is nearby. Open OpenGarden on your Mac, on the same Wi-Fi as this phone."
                    else "None of your Macs here can play this phone’s sound yet. Update OpenGarden on them.",
                    onClose = ::finish,
                ) { device ->
                    live.remember(device.id)
                    if (Kind.APP !in live.offer().sends) {
                        Toast.makeText(this, live.offer().needs[Kind.APP] ?: "This phone can’t send its sound yet.", Toast.LENGTH_LONG).show()
                    } else {
                        live.playOn(device.id).whenComplete { _, error ->
                            if (error != null) runOnUiThread {
                                Toast.makeText(this, (error.cause ?: error).message ?: "Couldn’t play on ${device.name}.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    finish()
                }
            }
        }
    }

    companion object {
        fun intent(context: Context) = Intent(context, PlayOnChoice::class.java)
    }
}

/** A list of the garden's computers to choose one from, in the share sheet's look. */
@Composable
internal fun Chooser(title: String, what: String, devices: () -> List<DeviceRecord>, none: String, onClose: () -> Unit, onPick: (DeviceRecord) -> Unit) {
    val look = LocalLook.current
    val garden = (LocalContext.current.applicationContext as LibrePodsApplication).garden
    val state by garden.state.collectAsState()
    val list = remember(state) { devices() }
    Column(Modifier.fillMaxSize().background(look.colors.ground).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(Icons.Close, "Close", onClose)
            Say(title, look.type.label, Modifier.weight(1f), color = look.colors.quiet, align = TextAlign.Center)
            Spacer(Modifier.size(44.dp))
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Say(what, look.type.name)
            if (list.isEmpty()) {
                Say(none, look.type.body, color = look.colors.quiet)
            } else {
                Card {
                    list.forEachIndexed { index, record ->
                        if (index > 0) Hairline(84.dp)
                        DeviceRow(Lines.member(record, state)) { onPick(record) }
                    }
                }
            }
        }
    }
}
