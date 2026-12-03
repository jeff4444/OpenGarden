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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Readiness
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch

/**
 * Shows [content] when the tab can answer; otherwise says what it needs and where, with the way
 * to ask for it there. Every tab but Overview goes through this.
 */
@Composable
internal fun Gate(model: DevicePageModel, category: Category, compact: Boolean, content: @Composable () -> Unit) {
    val offer = model.offer(category)
    when {
        offer == null && model.catalogue == null -> Column(Modifier.fillMaxSize()) {
            if (!compact) PaneHead(PageWords.tab(category), null)
            Fetching(PageWords.getting(null, model.name))
        }
        offer == null -> Column(Modifier.fillMaxSize()) {
            if (!compact) PaneHead(PageWords.tab(category), null)
            Empty("${model.name} doesn’t share ${PageWords.tab(category).lowercase()} any more. Its own page has the switch.")
        }
        offer.readiness == Readiness.NEEDS_PERMISSION -> NeedsPermission(model, category, offer.needs, compact, waiting = offer.waiting)
        else -> content()
    }
}

/** What a tab needs on the device before it can show anything, and the button that asks there. */
@Composable
internal fun NeedsPermission(model: DevicePageModel, category: Category, needs: String?, compact: Boolean, waiting: Boolean = false) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var asked by remember(model.id, category) { mutableStateOf<String?>(null) }
    var stopping by remember(model.id, category) { mutableStateOf(false) }
    val name = model.name
    val what = PageWords.tab(category).lowercase()
    val app = when (model.device.kind) {
        DeviceKind.PHONE -> "the phone"
        DeviceKind.MAC -> "the Mac"
        else -> "the PC"
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (!compact) PaneHead(PageWords.tab(category), "On $name")
        Box(Modifier.fillMaxWidth().weight(1f, fill = false).padding(vertical = if (compact) 0.dp else 24.dp), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(Modifier.size(56.dp).clip(CircleShape).background(look.colors.tint), contentAlignment = Alignment.Center) {
                    Icon(tabIcon(category), look.colors.accent, 24.dp)
                }
                Say(needs ?: "${PageWords.tab(category)} need a permission on $name", look.type.askHeading, Modifier.semantics { heading() }, align = TextAlign.Center)
                val asking = asking(model.device.kind, category, name, what, app, waiting)
                Say(
                    asking.lead,
                    look.type.note,
                    color = look.colors.quiet,
                    align = TextAlign.Center,
                )
                if (!model.device.here) {
                    Say("$name is away. Ask when it’s back.", look.type.noteStrong, color = look.colors.quiet, align = TextAlign.Center)
                } else {
                    Pressable(
                        {
                            asked = "Asking…"
                            scope.launch {
                                asked = runCatching { model.pages.askPermission(model.id, category).await() }
                                    .fold({ asking.asked }, { failure(it, name).words })
                            }
                        },
                        RoundedCornerShape(24.dp),
                        look.colors.accent,
                        Modifier.height(48.dp).padding(top = 0.dp),
                    ) {
                        Say("Ask on $name", look.type.bodyStrong, Modifier.padding(horizontal = 24.dp), color = look.colors.onAccent)
                    }
                    asked?.let { Say(it, look.type.small, color = look.colors.quiet, align = TextAlign.Center) }
                }
                Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(1.dp).background(look.colors.hairline))
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    asking.steps.forEachIndexed { i, step -> Numbered(i + 1, step) }
                }
                Pressable({ stopping = !stopping }, RoundedCornerShape(18.dp), androidx.compose.ui.graphics.Color.Transparent, Modifier.height(36.dp), gives = false) {
                    Say("Stop sharing $what from $name", look.type.small.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), Modifier.padding(horizontal = 14.dp), color = look.colors.quiet)
                }
                if (stopping) {
                    Say(
                        "On $name, open OpenGarden, then its own page, and switch ${PageWords.tab(category)} off under Shared with your garden. The tab goes from here too.",
                        look.type.small,
                        color = look.colors.quiet,
                        align = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** What happens on the device when it's asked, said before (lead, steps) and after (asked) pressing Ask. */
internal class Asking(val lead: String, val asked: String, val steps: List<String>)

/**
 * How [kind] of device asks for [category]: a phone puts up a notification that opens the switch;
 * a Mac asks with macOS's own question, or opens System Settings where there is no question
 * (Full Disk Access, for Messages). [waiting]: the person there hasn't chosen to share it yet,
 * which is put to them first (and the system's own question after, if it has one).
 */
internal fun asking(kind: DeviceKind, category: Category, name: String, what: String, app: String, waiting: Boolean = false): Asking {
    val notYet = "OpenGarden on $app hasn’t been allowed to ${reach(category)} yet."
    return when {
        waiting && kind == DeviceKind.PHONE -> Asking(
            "Your $what on $name aren’t shared with your garden yet. Ask, and a notification on $name lets you choose.",
            "Asked. Look for the notification on $name.",
            listOf("A notification from OpenGarden appears on $name.", "Tap it, read what would be shared, then Continue (and Allow, if Android asks).", "The $what show here as soon as they’re shared."),
        )
        kind == DeviceKind.PHONE -> Asking(
            "$notYet Ask, and a notification on $name takes you straight to the switch.",
            "Asked. Look for the notification on $name.",
            listOf("A notification from OpenGarden appears on $name.", "Tap it, read what would be shared, then Continue and Allow.", "The $what show here as soon as it’s allowed."),
        )
        kind == DeviceKind.MAC && category == Category.MESSAGES -> Asking(
            "OpenGarden on the Mac needs Full Disk Access to read Messages. Ask, and System Settings opens on $name at that switch.",
            "Asked. System Settings is open on $name.",
            listOf(
                "System Settings opens on $name at Privacy & Security, Full Disk Access.",
                "Turn on OpenGarden there.",
                "Your messages show here as soon as it’s on.",
            ),
        )
        kind == DeviceKind.MAC -> Asking(
            "$notYet Ask, and macOS asks you on $name.",
            "Asked. Look for macOS’s question on $name.",
            listOf(
                if (category == Category.FILES) "macOS asks on $name whether OpenGarden may see each folder." else "macOS asks on $name whether OpenGarden may see your $what.",
                "Choose Allow. If you said no before, System Settings opens instead: turn on OpenGarden there.",
                "The $what show here as soon as it’s allowed.",
            ),
        )
        else -> Asking(
            "$notYet Ask, and $name asks you there.",
            "Asked. Look on $name.",
            listOf("$name asks whether OpenGarden may see your $what.", "Choose Allow.", "The $what show here as soon as it’s allowed."),
        )
    }
}

/**
 * One thing in a tab that needs a permission on the device (a Mac's Desktop folder, say), in the
 * device's own words, with Ask there and Try again once it is allowed.
 */
@Composable
internal fun AskHere(model: DevicePageModel, category: Category, words: String, onRetry: () -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var asked by remember(model.id, words) { mutableStateOf<String?>(null) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(look.colors.tint), contentAlignment = Alignment.Center) {
                Icon(tabIcon(category), look.colors.accent, 18.dp)
            }
            Say(words, look.type.note, Modifier.weight(1f))
        }
        asked?.let { Say(it, look.type.small, color = look.colors.quiet) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (model.device.here) SmallButton("Ask on ${model.name}", {
                asked = "Asking…"
                scope.launch {
                    asked = runCatching { model.pages.askPermission(model.id, category).await() }
                        .fold({ "Asked. Answer it on ${model.name}, then try again." }, { failure(it, model.name).words })
                }
            }, strong = true, height = 36.dp)
            SmallButton("Try again", onRetry, height = 36.dp)
        }
    }
}

private fun reach(category: Category): String = when (category) {
    Category.FILES -> "see its files"
    Category.PHOTOS -> "see its photos"
    Category.CONTACTS -> "read its contacts"
    Category.NOTIFICATIONS -> "read its notifications"
    Category.MESSAGES -> "read its messages"
    Category.OVERVIEW -> "read its state"
}

@Composable
private fun Numbered(number: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        StepNumber(number, strong = false, size = 24.dp)
        Say(text, look.type.small, Modifier.padding(top = 3.dp), color = look.colors.text)
    }
}
