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

package dev.opengarden.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.opengarden.core.activity.Activities
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.ActivityWords
import dev.opengarden.core.activity.Doing
import dev.opengarden.ui.Icon
import dev.opengarden.ui.Icons
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.Pressable
import dev.opengarden.ui.Say
import dev.opengarden.ui.Wording

private val look @Composable get() = LocalLook.current

/**
 * The panel's "Happening here": what other devices are doing with this computer now, and did
 * lately, from the same feed as its notifications ([DesktopActivities]).
 */
class MenuHappening(
    val activities: List<Activity>,
    /** What showing files in their folder is called here: "Show in Finder", "Show in Explorer". */
    val reveal: String,
    /** Whether files sent here are still where they were put, so Show has something to show. */
    val canShow: (Activity) -> Boolean,
    val stop: (String) -> Unit,
    val show: (String) -> Unit,
    val clear: (String) -> Unit,
    /** For "5 minutes ago". */
    val now: Long = System.currentTimeMillis(),
)

/** At most this many finished ones are listed; what goes on is always listed. */
private const val FINISHED = 4

/**
 * A card at the top of the panel while anything is happening or happened lately: one row each,
 * what goes on first with its live dot and Stop, then what is over, newest first, with Show in
 * Finder for files and a way to clear it. Nothing when there's nothing.
 */
@Composable
internal fun Happening(happening: MenuHappening) {
    val going = happening.activities.filter { it.ongoing }.sortedByDescending { it.at }
    val done = happening.activities.filter { !it.ongoing }.sortedByDescending { it.at }
    if (going.isEmpty() && done.isEmpty()) return
    val rows = going + done.take(FINISHED)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
            Say(ActivityWords.HAPPENING, look.type.tinyLabel, Modifier.weight(1f), color = look.colors.quiet, lines = 1)
            if (done.size > 1) {
                Pressable({ done.forEach { happening.clear(it.key) } }, RoundedCornerShape(14.dp), look.colors.card, Modifier.height(28.dp), says = "Clear what’s over") {
                    Say("Clear all", look.type.tinyLabel, Modifier.padding(horizontal = 10.dp), color = look.colors.accent)
                }
            }
        }
        rows.forEachIndexed { index, activity ->
            key(activity.key) {
                if (index > 0) Box(Modifier.padding(start = 46.dp).fillMaxWidth().height(1.dp).background(look.colors.hairline))
                HappeningRow(activity, happening)
            }
        }
        if (done.size > FINISHED) {
            val more = done.size - FINISHED
            Say("${Wording.counted(more)} more, earlier", look.type.tiny, Modifier.padding(start = 46.dp, bottom = 6.dp), color = look.colors.quiet)
        }
    }
}

@Composable
private fun HappeningRow(activity: Activity, happening: MenuHappening) {
    val going = activity.ongoing
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(if (going) look.colors.tint else look.colors.well), contentAlignment = Alignment.Center) {
            Icon(icon(activity.doing), if (going) look.colors.accent else look.colors.text, 18.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say(activity.title, look.type.itemStrong, lines = 2)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // What goes on says so in the accent, beside its live dot.
                if (going) Box(Modifier.size(6.dp).clip(CircleShape).background(look.colors.accent))
                Say(
                    if (going) activity.text ?: ActivityWords.started(activity.at, happening.now)
                    // When comes first, so a long file name can't push it out of sight.
                    else listOfNotNull(ActivityWords.ago(activity.at, happening.now).replaceFirstChar { it.uppercase() }, activity.text).joinToString(" · "),
                    if (going) look.type.tinyStrong else look.type.tiny,
                    color = if (going) look.colors.accent else look.colors.quiet,
                    lines = 1,
                )
            }
        }
        if (Activities.stoppable(activity, happening.now)) {
            Pressable({ happening.stop(activity.key) }, RoundedCornerShape(17.dp), look.colors.well, Modifier.height(34.dp), says = "${activity.stopLabel}: ${activity.title}") {
                Say(activity.stopLabel, look.type.tinyLabel, Modifier.padding(horizontal = 12.dp))
            }
        }
        if (activity.doing == Doing.SENT_FILES && happening.canShow(activity)) {
            Pressable({ happening.show(activity.key) }, CircleShape, look.colors.well, Modifier.size(34.dp), says = happening.reveal) {
                Icon(Icons.Folder, look.colors.text, 16.dp)
            }
        }
        if (!going) {
            Pressable({ happening.clear(activity.key) }, CircleShape, look.colors.card, Modifier.size(28.dp), says = "Clear: ${activity.title}") {
                Icon(Icons.Close, look.colors.quiet, 12.dp)
            }
        }
    }
}

/** Each kind's picture, as the rest of the app draws the same things. */
private fun icon(doing: Doing): ImageVector = when (doing) {
    Doing.SCREEN, Doing.CONTROL -> Icons.Display
    Doing.SOUND -> Icons.Sound
    Doing.CAMERA -> Icons.Camera
    Doing.TAKING_FILES -> Icons.Up
    Doing.SENT_FILES -> Icons.File
    Doing.LOOKED -> Icons.Photos
    Doing.SENT_TEXT -> Icons.Messages
    Doing.ANSWERED_NOTIFICATION -> Icons.Bell
    Doing.JOINED -> Icons.Plus
    Doing.TURNED_AWAY -> Icons.Lock
    Doing.MERGED -> Icons.Garden
}
