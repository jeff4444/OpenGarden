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

package dev.opengarden.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord

/** What the merge screen is doing. */
sealed interface Merging {
    /** Asking the person. */
    data object Asking : Merging
    /** They said yes; it is under way. */
    data object Working : Merging
    /** That didn't work: [what] says what happened, and the person can try again. */
    data class Problem(val what: String) : Merging
}

/** The words of the merge screens, the same on every device. */
object MergeWords {
    const val TITLE = "Merge your two gardens?"

    /** Under the title, on a phone that scanned [other]'s code: this phone's garden goes into [other]'s. */
    fun how(other: String) =
        "This phone’s garden goes into ${other}’s: every device in it joins that garden, your earbuds too. Devices that are off now join when they’re next on."

    /** On a computer, before it shows its code for merging: [here]'s garden goes into the phone's. */
    fun howHere(here: String) =
        "${here.replaceFirstChar { it.uppercase() }}’s garden goes into another: a phone in that garden scans the code shown next, and every device here joins it, your earbuds too. Devices that are off now join when they’re next on."

    /**
     * The devices of this garden on a version that can't follow a merge ([names]): said before the
     * person says yes, or null if there are none.
     */
    fun leftBehind(names: List<String>): String? = when {
        names.isEmpty() -> null
        names.size == 1 -> "${names[0]} is on an older version of OpenGarden and won’t come along. Update it first."
        names.size <= 3 -> "${dev.opengarden.core.activity.ActivityWords.list(names)} are on an older version of OpenGarden and won’t come along. Update them first."
        else -> "${Wording.counted(names.size)} devices are on an older version of OpenGarden and won’t come along. Update them first."
    }

    /** This garden's phones and computers on a version that makes no proofs of admission, so can't follow a merge. */
    fun behind(devices: List<DeviceRecord>, self: String): List<String> =
        devices.filter { it.kind != DeviceKind.EARBUDS && it.id != self && dev.opengarden.core.Garden.ADMITS !in it.features }.map { it.name }.sorted()

    const val YES = "Merge them"
    const val NO = "Keep them apart"
    const val WORKING = "Merging your gardens…"

    /** The quiet line at the bottom: it is the person's yes, and only theirs. */
    const val ONLY_YOU = "Gardens merge only when you say so here. A neighbour’s garden on the same Wi-Fi stays apart."

    /** What [garden]'s devices are called, as a heading: "In this phone’s garden". */
    fun yours(here: String) = "In ${here}’s garden"

    const val THEIRS = "In the other garden"

    fun couldNotReach(other: String) = "Couldn’t reach $other. Keep its code on screen, check both are on the same Wi-Fi, and try again."

    fun sameGarden(other: String) = "$other is already in your garden."

    fun older(other: String) = "That code is from an older version of OpenGarden. Update it on $other, then scan its code again to merge your gardens."
}

/**
 * "Merge your two gardens?": on a phone already in a garden that scanned another garden's code
 * ([theirs], that garden's devices). Nothing merges until the person says yes ([onMerge]).
 */
@Composable
fun MergeScreen(
    /** How this device calls itself: "this phone". */
    here: String,
    /** The device that showed the code: "Pixel 6a". */
    other: String,
    yours: List<DeviceRecord>,
    theirs: List<DeviceRecord>,
    /** This garden's devices that won't come along ([MergeWords.behind]). */
    behind: List<String> = emptyList(),
    merging: Merging,
    onMerge: () -> Unit,
    onKeepApart: () -> Unit,
) {
    Ground {
        StepBar(null, onKeepApart, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Say(MergeWords.TITLE, look.type.heading, Modifier.semantics { heading() })
                Say(MergeWords.how(other), look.type.body, color = look.colors.quiet)
            }
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Section(MergeWords.yours(here)) { Gathered(yours) }
                Section(MergeWords.THEIRS) { Gathered(theirs) }
            }
            MergeWords.leftBehind(behind)?.let { warning ->
                Say(warning, look.type.body, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(16.dp))
            }
            if (merging is Merging.Problem) {
                Say(merging.what, look.type.body, Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(16.dp))
            }
        }
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 24.dp, top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Note(Icons.Lock, MergeWords.ONLY_YOU)
            if (merging == Merging.Working) {
                Say(MergeWords.WORKING, look.type.bodyStrong, Modifier.fillMaxWidth().padding(vertical = 16.dp), color = look.colors.accent)
            } else {
                MainButton(MergeWords.YES, onMerge)
                PlainButton(MergeWords.NO, onKeepApart)
            }
        }
    }
}

/** A garden's devices, as rows that say what each is: its phones and computers first, then earbuds. */
@Composable
private fun Gathered(devices: List<DeviceRecord>) {
    val sorted = devices.sortedWith(compareBy({ it.kind == DeviceKind.EARBUDS }, { it.name.lowercase() }))
    for ((index, device) in sorted.withIndex()) {
        if (index > 0) Hairline(84.dp)
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) { DevicePicture(PictureOf(device), Modifier.size(56.dp)) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Say(device.name, look.type.rowTitle, lines = 1)
                Say(Wording.kind(device.kind), look.type.small, color = look.colors.quiet, lines = 1)
            }
        }
    }
}
