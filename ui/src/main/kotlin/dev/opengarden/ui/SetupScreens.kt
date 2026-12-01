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
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Qr

/** The head of a step: which one it is, what to do, and a sentence on how. */
@Composable
private fun StepHead(step: Step?, title: String, how: String, optional: Boolean = false) {
    Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val which = listOfNotNull(step?.takeIf { it.of > 1 }?.let { "Step ${it.number} of ${it.of}" }, "Optional".takeIf { optional }).joinToString(" · ")
        if (which.isNotEmpty()) Say(which, look.type.label, color = look.colors.accent)
        Say(title, look.type.heading, Modifier.semantics { heading() })
        Say(how, look.type.body, color = look.colors.quiet)
    }
}

/** What the scan screen is doing with what the camera sees. */
sealed interface Scanning {
    /** Looking for a code. */
    data object Looking : Scanning
    /** Read a code; acting on it. [what] says so: "Joining your garden…". */
    data class Working(val what: String) : Scanning
    /** That didn't work. [what] says what happened; [fix] names the way out, if there is a button for it. */
    data class Problem(val what: String, val fix: String? = null) : Scanning
}

/**
 * Scanning a code, for either reason: a new phone joining ([step] is set, it is part of setup), or
 * a phone in the garden letting a Mac in. The platform supplies the [camera] view.
 */
@Composable
fun ScanScreen(
    step: Step?,
    title: String,
    how: String,
    cameraAllowed: Boolean,
    onAllowCamera: () -> Unit,
    scanning: Scanning,
    /**
     * Whether the same button also asks to reach devices on this Wi-Fi: a code read is acted on at
     * once, over the network, so on a phone that has to ask for that too (Android 17's "Nearby
     * devices"), it is asked before scanning rather than failing after.
     */
    alsoNetwork: Boolean = false,
    onFix: () -> Unit,
    onBack: () -> Unit,
    camera: @Composable (Modifier) -> Unit,
) {
    Ground {
        StepBar(step, onBack, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            StepHead(step, title, how)
            Box(
                Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp).fillMaxWidth().height(350.dp).clip(RoundedCornerShape(32.dp)).background(look.colors.ink),
                contentAlignment = Alignment.Center,
            ) {
                if (cameraAllowed) {
                    camera(Modifier.fillMaxSize())
                    Finder()
                    val says = when (scanning) {
                        Scanning.Looking -> "Point it at the code."
                        is Scanning.Working -> scanning.what
                        is Scanning.Problem -> null
                    }
                    if (says != null) {
                        Say(
                            says,
                            look.type.note,
                            Modifier.align(Alignment.BottomCenter).padding(bottom = 18.dp).clip(RoundedCornerShape(14.dp)).background(Color(0x99000000)).padding(horizontal = 12.dp, vertical = 6.dp),
                            color = look.colors.onInk,
                        )
                    }
                } else {
                    Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Say(
                            if (alsoNetwork) "OpenGarden needs the camera to read the code, and to reach your devices on this Wi-Fi (Android calls it Nearby devices). Your other devices can use the camera only if you share it with them later."
                            else "OpenGarden needs the camera to read the code. Your other devices can use it only if you share it with them later.",
                            look.type.note, color = look.colors.onInk, align = TextAlign.Center,
                        )
                        PillButton(if (alsoNetwork) "Allow" else "Allow the camera", onAllowCamera, strong = true)
                    }
                }
            }
            if (scanning is Scanning.Problem) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Say(scanning.what, look.type.body, Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(16.dp))
                    if (scanning.fix != null) PillButton(scanning.fix, onFix, strong = true, modifier = Modifier.align(Alignment.CenterHorizontally))
                }
            }
        }
        Note(Icons.Lock, "The code never leaves the two screens. Nothing is sent to anyone else.", Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 24.dp))
    }
}

/** The four corners that say where to hold the code. */
@Composable
private fun Finder() {
    Box(
        Modifier.size(216.dp).drawBehind {
            val arm = 44.dp.toPx()
            val bend = 16.dp.toPx()
            val pen = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
            fun corner(flipX: Boolean, flipY: Boolean) {
                val x = if (flipX) size.width else 0f
                val y = if (flipY) size.height else 0f
                val dx = if (flipX) -1f else 1f
                val dy = if (flipY) -1f else 1f
                val path = Path().apply {
                    moveTo(x, y + dy * arm)
                    lineTo(x, y + dy * bend)
                    quadraticTo(x, y, x + dx * bend, y)
                    lineTo(x + dx * arm, y)
                }
                drawPath(path, Color.White, style = pen)
            }
            corner(false, false); corner(true, false); corner(false, true); corner(true, true)
        },
    )
}

/** One thing the app needs allowed, with a sentence on why. */
data class Allowance(val title: String, val why: String, val allowed: Boolean, val onAllow: () -> Unit) {
    /** What its button says. */
    var button: String = "Allow"
        private set

    /** One whose button says [button] ("Share"). */
    constructor(title: String, why: String, allowed: Boolean, button: String, onAllow: () -> Unit) : this(title, why, allowed, onAllow) {
        this.button = button
    }
}

/**
 * "Allow what it needs": everything the platform has to be asked for, once, in order. The first
 * one still to do has the strong button. [welcome] is the news from the step before, if any.
 * [shared] are the optional ones after: what this device could show the others, each asked for
 * on its own.
 */
@Composable
fun AllowScreen(
    step: Step?,
    welcome: Pair<String, String?>?,
    allowances: List<Allowance>,
    canContinue: Boolean,
    hint: String,
    onContinue: () -> Unit,
    onBack: (() -> Unit)?,
    shared: List<Allowance> = emptyList(),
) {
    Ground {
        // Nothing to go back to and no steps to count: no bar, just a little air.
        if (step != null || onBack != null) StepBar(step, onBack, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (welcome != null) Banner(welcome.first, welcome.second, Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp))
            StepHead(step, "Allow what it needs", "${counted(allowances.size)} things, each asked once.")
            Card(Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 12.dp)) { AllowRows(allowances) }
            if (shared.isNotEmpty()) {
                Section("Share with your garden", Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) { AllowRows(shared, strong = false) }
                Say(
                    "Optional. Your other devices see none of this until you share it, here or later on this phone’s page.",
                    look.type.small,
                    Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 12.dp),
                    color = look.colors.quiet,
                )
            }
        }
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Say(hint, look.type.small, Modifier.fillMaxWidth(), color = look.colors.quiet, align = TextAlign.Center)
            MainButton("Continue", onContinue, enabled = canContinue)
        }
    }
}

/** The rows of [AllowScreen], on their own so a device's page can show them again later. [strong]: the next to do stands out. */
@Composable
fun AllowRows(allowances: List<Allowance>, strong: Boolean = true) {
    val next = if (strong) allowances.indexOfFirst { !it.allowed } else -1
    allowances.forEachIndexed { index, item ->
        if (index > 0) Hairline(inset = 16.dp)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say(item.title, look.type.bodyStrong)
                Say(item.why, look.type.small, color = look.colors.quiet)
            }
            if (item.allowed) {
                Box(Modifier.size(32.dp).clip(CircleShape).background(look.colors.tint).semantics { contentDescription = "Allowed" }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Check, look.colors.accent, 18.dp)
                }
            } else {
                PillButton(item.button, item.onAllow, strong = index == next)
            }
        }
    }
}

/** What a phone's own page says about its shared clipboard. */
class ClipboardView(
    /** Whether the person wants it shared; null while there is nothing to switch yet (not set up). */
    val on: Boolean?,
    /** One line: who it is shared with, or why it isn't. */
    val line: String,
    /** The line is good news. */
    val live: Boolean = false,
    /** What went wrong and what to do, in full, when something did. */
    val problem: String? = null,
    /** The one thing to do about it ("Set up", "Reconnect"), if there is one. */
    val action: String? = null,
)

/** The shared clipboard on a phone's own page: the switch, how it is doing, and the way out when it isn't. */
@Composable
fun ClipboardRows(view: ClipboardView, onChange: (Boolean) -> Unit, onAction: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say("Share what you copy", look.type.bodyStrong)
            Say(view.line, look.type.small, color = if (view.live) look.colors.accent else look.colors.quiet)
        }
        when {
            view.on != null -> Toggle(view.on, "Share what you copy", onChange)
            view.action != null && view.problem == null -> PillButton(view.action, onAction, strong = true)
        }
    }
    if (view.problem != null) {
        Hairline(inset = 16.dp)
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Say(view.problem, look.type.small, color = look.colors.quiet)
            if (view.action != null) PillButton(view.action, onAction, strong = true)
        }
    }
}

private fun counted(n: Int): String = listOf("No", "One", "Two", "Three", "Four", "Five", "Six").getOrElse(n) { n.toString() }

/** Where the one-time step that lets the clipboard be shared in the background has got to. */
sealed interface HelperStep {
    /** Not begun: the instructions, and the button that begins. */
    data object ToDo : HelperStep
    /** The notification is up and waiting for the six digits. */
    data object WaitingForCode : HelperStep
    /** The digits are in; pairing, then starting. [what] says which. */
    data class Working(val what: String) : HelperStep
    /** It didn't work. [what] says what happened and what to do. */
    data class Problem(val what: String) : HelperStep
    data object Done : HelperStep
}

/**
 * "Share what you copy": the one-time step that lets a phone share its clipboard while the app
 * isn't open. Optional; everything else works without it. The pairing code is typed into a
 * notification, not here: Android closes its pairing screen as soon as the person leaves it,
 * and the notification shade is the one place to type without leaving.
 */
@Composable
fun ClipboardSetupScreen(
    step: Step?,
    at: HelperStep,
    onBegin: () -> Unit,
    onSkip: () -> Unit,
    onDone: () -> Unit,
    onBack: (() -> Unit)?,
    /** Developer options are still off on this phone (they are on every new phone): that comes first, and [onBegin] goes there. */
    developerOptionsOff: Boolean = false,
) {
    Ground {
        if (step != null || onBack != null) StepBar(step, onBack, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            StepHead(
                step,
                "Share what you copy",
                "Android lets apps read what you copy only while they’re open. One setting lets OpenGarden share it with your other devices in the background. You do this once.",
                optional = true,
            )
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (at) {
                    HelperStep.Done -> Banner("Done. What you copy is shared in the background.", "Copy on any of your devices, paste on any other.")
                    is HelperStep.Working -> Banner(at.what, "This takes a few seconds.")
                    is HelperStep.Problem -> Say(at.what, look.type.body, Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(16.dp))
                    else -> Unit
                }
                if (developerOptionsOff && at != HelperStep.Done) {
                    // Not a banner: those say that something worked.
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Say("First, turn on Developer options", look.type.bodyStrong)
                            Say("They’re off on this phone. In About phone, tap Build number seven times, then come back here.", look.type.small, color = look.colors.quiet)
                        }
                    }
                }
                if (at != HelperStep.Done) {
                    Card {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            Numbered(1, "Turn on Wireless debugging", "The button below takes you to it, in Developer options. Switch it on and allow it on your Wi-Fi.")
                            Hairline(inset = 42.dp)
                            Numbered(2, "Tap Pair device with pairing code", "It is inside Wireless debugging: tap the words, not the switch. Six digits appear. Stay on that screen.")
                            Hairline(inset = 42.dp)
                            Numbered(3, "Swipe down and type the digits here", "Into the OpenGarden notification, which looks like this:")
                        }
                    }
                    // A picture of the notification, so it is known when it is seen.
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card).border(1.dp, look.colors.hairline, RoundedCornerShape(24.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Mark, look.colors.accent, 20.dp)
                            Say("OpenGarden · now", look.type.tiny, color = look.colors.quiet)
                        }
                        Say("Type the six digits from the pairing screen", look.type.noteStrong)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(22.dp)).border(1.dp, look.colors.track, RoundedCornerShape(22.dp)), contentAlignment = Alignment.CenterStart) {
                                Say("0 0 0 0 0 0", look.type.rowTitle, Modifier.padding(horizontal = 16.dp), color = look.colors.faint)
                            }
                            Box(Modifier.size(44.dp).clip(CircleShape).background(look.colors.accent), contentAlignment = Alignment.Center) {
                                Icon(Icons.Forward, look.colors.onAccent, 18.dp)
                            }
                        }
                    }
                }
            }
        }
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                at == HelperStep.Done -> MainButton("Continue", onDone)
                developerOptionsOff -> MainButton("Open About phone", onBegin)
                at is HelperStep.Working -> MainButton("Open Developer options", onBegin, enabled = false)
                at == HelperStep.ToDo -> MainButton("Open Developer options", onBegin)
                else -> MainButton("Open Developer options again", onBegin)
            }
            if (at != HelperStep.Done) LinkButton("Skip for now. Everything else works without it", onSkip)
        }
    }
}

@Composable
private fun Numbered(number: Int, title: String, how: String) {
    Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(look.colors.accent), contentAlignment = Alignment.Center) {
            Say(number.toString(), look.type.noteStrong, color = look.colors.onAccent)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say(title, look.type.bodyStrong)
            Say(how, look.type.small, color = look.colors.quiet)
        }
    }
}

/** What the add-a-device screen has to show besides its fixed words. */
data class AddView(
    /** The code for another phone to scan, or null with [problem] saying why there isn't one. */
    val code: Qr?,
    val problem: String? = null,
    /** A device that joined while this screen was open, by name. */
    val joined: String? = null,
)

/** Adding a device: a code for a phone to scan, the way to add a Mac or a PC, and how earbuds get in. */
@Composable
fun AddDeviceScreen(view: AddView, onClose: () -> Unit, onScanMac: () -> Unit, onPairEarbuds: () -> Unit) {
    Ground {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            RoundButton(Icons.Close, "Close", onClose)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Say("Add a device", look.type.heading, Modifier.semantics { heading() })
                Say("One scan, and it knows every other device in your garden.", look.type.body, color = look.colors.quiet)
            }
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (view.joined != null) Banner("${view.joined} joined your garden.", "It already knows every device here.")
                Card {
                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Say("A phone or tablet", look.type.cardTitle)
                            Say("Open OpenGarden on it, tap Join one I already have, and point it at this code.", look.type.note, color = look.colors.quiet)
                        }
                        if (view.code != null) {
                            QrPicture(view.code)
                            Say("Shown only while this screen is open. Anyone who scans it joins your garden.", look.type.small, color = look.colors.quiet, align = TextAlign.Center)
                        } else {
                            Say(
                                view.problem ?: "Getting the code ready…",
                                look.type.note,
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(look.colors.well).padding(16.dp),
                                align = TextAlign.Center,
                            )
                        }
                    }
                }
                Pressable(onScanMac, RoundedCornerShape(24.dp), look.colors.card, Modifier.fillMaxWidth().heightIn(min = 84.dp), align = Alignment.CenterStart) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        DevicePicture(PictureOf(DeviceKind.MAC), Modifier.size(56.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Say("A Mac or PC", look.type.cardTitle)
                            Say("Open OpenGarden on the computer, then scan the code on its screen.", look.type.note, color = look.colors.quiet)
                        }
                        Say("Scan", look.type.noteStrong, Modifier.clip(RoundedCornerShape(16.dp)).background(look.colors.accent).padding(horizontal = 14.dp, vertical = 8.dp), color = look.colors.onAccent)
                    }
                }
                // Two gardens made by mistake, or one for each device: one scan merges them.
                Pressable(onScanMac, RoundedCornerShape(24.dp), look.colors.card, Modifier.fillMaxWidth().heightIn(min = 84.dp), align = Alignment.CenterStart) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Box(Modifier.size(56.dp).clip(CircleShape).background(look.colors.well), contentAlignment = Alignment.Center) { Icon(Icons.Garden, look.colors.accent, 26.dp) }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Say("Another garden", look.type.cardTitle)
                            Say("Move this phone’s garden into it: scan the code a device there shows when you add a device.", look.type.note, color = look.colors.quiet)
                        }
                        Say("Scan", look.type.noteStrong, Modifier.clip(RoundedCornerShape(16.dp)).background(look.colors.well).padding(horizontal = 14.dp, vertical = 8.dp))
                    }
                }
                Pressable(onPairEarbuds, RoundedCornerShape(24.dp), look.colors.card, Modifier.fillMaxWidth().heightIn(min = 84.dp), align = Alignment.CenterStart) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        DevicePicture(PictureOf(DeviceKind.EARBUDS), Modifier.size(56.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Say("Earbuds", look.type.cardTitle)
                            Say("Pair them with this phone in Bluetooth settings. They appear in your garden by themselves.", look.type.note, color = look.colors.quiet)
                        }
                        Icon(Icons.Forward, look.colors.faint, 18.dp)
                    }
                }
            }
        }
    }
}

/**
 * A question that needs a yes before something that can't be undone, or ([danger] false) before
 * something the person should choose knowingly, like sharing their messages.
 */
@Composable
fun ConfirmSheet(title: String, body: String, yes: String, onYes: () -> Unit, onNo: () -> Unit, danger: Boolean = true) {
    Dialog(onDismissRequest = onNo) {
        Column(
            Modifier.clip(RoundedCornerShape(28.dp)).background(look.colors.ground).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Say(title, look.type.name, Modifier.semantics { heading() })
            Say(body, look.type.body, color = look.colors.quiet)
            Spacer(Modifier.height(6.dp))
            if (danger) PlainButton(yes, onYes, color = look.colors.danger) else MainButton(yes, onYes)
            PlainButton("Cancel", onNo)
        }
    }
}
