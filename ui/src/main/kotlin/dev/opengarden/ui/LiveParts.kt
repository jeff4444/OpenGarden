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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.live.AudioWant
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.Offer
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Session
import dev.opengarden.core.live.VideoWant
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch

/*
 * Live sessions on the screens: the buttons that show another device's screen or play its app
 * here, the sessions running with it, and this device's own Screen switches. The design is the
 * Claude Doc "OpenGarden screens and casting: design", "How it looks" and "Permissions".
 */

/** What each button asks the other device to send. */
object LiveAsk {
    /**
     * A phone's whole screen, as it is: its sound comes here and the phone goes quiet, and the
     * mouse and keyboard here use it (only a phone with its helper sends a screen, and the
     * helper takes input too).
     */
    fun screen(): Request = Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, video = VideoWant(), audio = AudioWant(divert = true), control = true)

    /** A separate screen made on the phone for its apps, shown only here ("Apps on this Mac"). */
    fun apps(): Request = Request(Kind.SCREEN, display = Request.NEW_DISPLAY, video = VideoWant(), audio = AudioWant(divert = true), control = true)

    /** The app playing on the phone, its sound only, here; the phone goes quiet ("Play here"). */
    fun playHere(): Request = Request(Kind.APP, app = null, video = null, audio = AudioWant(divert = true))

    /**
     * The app playing on the phone with its picture, on a separate screen of its own ("With the
     * picture"). Asked as the app with a picture rather than a new screen with that app in it:
     * what the phone says is playing names the app as people know it, not its package.
     */
    fun withPicture(): Request = Request(Kind.APP, app = null, video = VideoWant(), audio = AudioWant(divert = true), control = true)

    /**
     * A computer's screen on this phone, with its sound (a computer can't go quiet for it). Its
     * first display, since nobody is at the computer to pick one; used by touch where it allows.
     */
    fun computer(offer: Offer): Request =
        Request(Kind.COMPUTER, display = offer.displays.firstOrNull()?.id, video = VideoWant(), audio = AudioWant(divert = false), control = offer.control)
}

/**
 * One way of seeing another device here, as its button shows it: whether it can start now (it is
 * offered and the device is here), why not in the device's own words ([Offer.needs]), and the
 * session when one is running.
 */
data class LiveChoice(
    val request: Request,
    val output: Output,
    val ready: Boolean,
    val needs: String?,
    val running: Session?,
)

/**
 * The ways of seeing a device that this device can show, from what each says it can send. Each
 * is null where there is nothing to show for it: the device doesn't send that at all (an older
 * app, a Screen switch that is off), or this device can't show it (a PC, for a phone, for now).
 */
object LiveChoices {
    /** A phone's whole screen, for a computer. */
    fun screen(live: Live, device: String, here: Boolean): LiveChoice? =
        choice(live, device, Kind.SCREEN, LiveAsk.screen(), Output.WINDOW, here) { it.request.display != Request.NEW_DISPLAY }

    /** A separate screen for a phone's apps: only where the phone has switched it on. */
    fun apps(live: Live, device: String, here: Boolean): LiveChoice? {
        val choice = choice(live, device, Kind.SCREEN, LiveAsk.apps(), Output.WINDOW, here) { it.request.display == Request.NEW_DISPLAY } ?: return null
        val offer = live.offer(device)
        // Not offered, it hides rather than waits: the Show its screen button says what the phone needs.
        return choice.takeIf { it.running != null || (offer?.separate == true && it.needs == null) }
    }

    /** The app playing on a phone, its sound only. */
    fun playHere(live: Live, device: String, here: Boolean): LiveChoice? =
        choice(live, device, Kind.APP, LiveAsk.playHere(), Output.NONE, here) { it.request.video == null }

    /** The same with its picture, which needs a separate screen on the phone. */
    fun withPicture(live: Live, device: String, here: Boolean): LiveChoice? {
        val choice = choice(live, device, Kind.APP, LiveAsk.withPicture(), Output.WINDOW, here) { it.request.video != null } ?: return null
        return choice.takeIf { it.running != null || (live.offer(device)?.separate == true && it.needs == null) }
    }

    /** A computer's screen, for a phone. */
    fun computer(live: Live, device: String, here: Boolean): LiveChoice? {
        val offer = live.offer(device) ?: return null
        return choice(live, device, Kind.COMPUTER, LiveAsk.computer(offer), Output.WINDOW, here) { true }
    }

    /** Any session running with [device], either way, that its row should say. */
    fun running(live: Live, device: String): List<Session> = live.sessions.filter { it.peer == device && it.kind != Kind.CAMERA }

    private fun choice(live: Live, device: String, kind: Kind, request: Request, output: Output, here: Boolean, mine: (Session) -> Boolean): LiveChoice? {
        if (kind !in live.ownOffer().shows) return null
        val offer = live.offer(device) ?: return null
        val running = live.sessions.firstOrNull { it.peer == device && !it.sending && it.kind == kind && mine(it) }
        val sends = kind in offer.sends
        val needs = offer.needs[kind]?.takeIf { !sends }
        if (!sends && needs == null && running == null) return null
        return LiveChoice(request, output, ready = sends && here, needs = needs, running = running)
    }
}

/** The kinds this device's Screen switch covers: its screen, an app's sound, a computer's screen. */
val ScreenKinds: Set<Kind> = setOf(Kind.SCREEN, Kind.APP, Kind.COMPUTER)

/**
 * Changes to live sessions, counted: a screen that reads this draws again when an offer or a
 * session changes. The service calls on its own thread; the count changes on the screen's.
 */
@Composable
internal fun liveChanges(live: Live?): Int {
    var changes by remember(live) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    DisposableEffect(live) {
        val listening = live?.listen(object : LiveListener {
            override fun offerChanged(device: String, offer: Offer?) { scope.launch { changes++ } }
            override fun sessionsChanged(sessions: List<Session>) { scope.launch { changes++ } }
            override fun ended(session: String, why: String?) { scope.launch { changes++ } }
        })
        onDispose { listening?.close() }
    }
    return changes
}

/** Starts [choice] with [device] (called [name]); null once it runs, or why it didn't, in words. */
suspend fun Live.begin(device: String, name: String, choice: LiveChoice): String? =
    runCatching { start(device, choice.request, choice.output).await() }.fold({ null }, { PageWords.liveFailed(it, name) })

/** A button in the accent's tint: the way to see another device here ("Show its screen", "Play here"). */
@Composable
internal fun TintButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, height: Dp = 40.dp, enabled: Boolean = true, padding: Dp = 18.dp) {
    val ink = if (enabled) look.colors.accent else look.colors.faint
    val inside: @Composable () -> Unit = {
        Row(Modifier.padding(horizontal = padding), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon != null) Icon(icon, ink, 16.dp)
            Say(text, look.type.itemStrong, color = ink, lines = 1)
        }
    }
    // As SmallButton does: one that can't be pressed now keeps its place and says so quietly.
    if (!enabled) {
        Box(modifier.height(height).clip(RoundedCornerShape(height / 2)).background(look.colors.well).semantics { contentDescription = "$text, not now" }, contentAlignment = Alignment.Center) { inside() }
        return
    }
    Pressable(onClick, RoundedCornerShape(height / 2), look.colors.tint, modifier.height(height)) { inside() }
}

/**
 * The screen buttons in a computer's side panel for a phone: Show its screen and, where the phone
 * allows it, Apps on this Mac. A running one says so, with Stop; one the phone can't send yet
 * says what it needs there, as a tab that needs a permission does.
 */
@Composable
internal fun ScreenActions(model: DevicePageModel) {
    val live = LocalLive.current ?: return
    if (model.device.own) return
    @Suppress("UNUSED_VARIABLE") val changes = liveChanges(live)
    val here = LocalPageHost.current?.here ?: "here"
    val screen = LiveChoices.screen(live, model.id, model.device.here)
    val apps = LiveChoices.apps(live, model.id, model.device.here)
    if (screen == null && apps == null) return
    val scope = rememberCoroutineScope()
    var said by remember(model.id) { mutableStateOf<String?>(null) }
    fun start(choice: LiveChoice) {
        said = PageWords.asking(model.name)
        scope.launch { said = live.begin(model.id, model.name, choice) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        screen?.let { choice ->
            val running = choice.running
            if (running != null) LiveRunning(PageWords.session(running, here) ?: "", { live.stop(running.id) })
            else TintButton("Show its screen", { start(choice) }, Modifier.fillMaxWidth(), icon = Icons.PhoneScreen, enabled = choice.ready, padding = 6.dp)
        }
        apps?.let { choice ->
            val running = choice.running
            if (running != null) LiveRunning(PageWords.session(running, here) ?: "", { live.stop(running.id) })
            else SmallButton("Apps on $here", { start(choice) }, Modifier.fillMaxWidth(), icon = Icons.Display, enabled = choice.ready, padding = 6.dp)
        }
        val needs = screen?.needs?.takeIf { screen.running == null }
        // Shown, but only watched: what to do on the phone to use it from here.
        val controlNeeds = live.offer(model.id)?.controlNeeds?.takeIf { screen != null && (screen.running?.request?.control == false || (screen.running == null && screen.ready)) }
        when {
            needs != null -> Needs(needs)
            said != null -> Say(said!!, look.type.tiny, color = look.colors.quiet)
            controlNeeds != null -> Say(controlNeeds, look.type.tiny, color = look.colors.quiet)
        }
    }
}

/** A session running, in a box of the accent's tint, with Stop: "Showing on this Mac". */
@Composable
internal fun LiveRunning(words: String, onStop: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp).clip(RoundedCornerShape(20.dp)).background(look.colors.tint).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(look.colors.accent))
        Say(words, look.type.small.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), Modifier.weight(1f), color = look.colors.onTint, lines = 1)
        SmallButton("Stop", onStop, height = 32.dp, small = true, color = look.colors.card)
    }
}

/** What the other device needs before it can send this, in its own words, as a permission card says it. */
@Composable
private fun Needs(words: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(look.colors.tint), contentAlignment = Alignment.Center) {
            Icon(Icons.PhoneScreen, look.colors.accent, 14.dp)
        }
        Say(words, look.type.tiny, Modifier.weight(1f), color = look.colors.quiet)
    }
}

/**
 * The same as cards, one row each, as a phone's page has Ring: a computer's screen on a phone
 * ("Show its screen"), and a phone's screens in a narrow window.
 */
@Composable
internal fun ScreenCard(model: DevicePageModel) {
    val live = LocalLive.current ?: return
    if (model.device.own) return
    @Suppress("UNUSED_VARIABLE") val changes = liveChanges(live)
    val here = LocalPageHost.current?.here ?: "here"
    val computer = model.device.kind != DeviceKind.PHONE
    val rows = if (computer) {
        listOfNotNull(LiveChoices.computer(live, model.id, model.device.here)?.let { it to "Show its screen" })
    } else {
        listOfNotNull(
            LiveChoices.screen(live, model.id, model.device.here)?.let { it to "Show its screen" },
            LiveChoices.apps(live, model.id, model.device.here)?.let { it to "Apps on $here" },
        )
    }
    if (rows.isEmpty()) return
    // Why it can only be watched from here, and what to do there, in the device's own words.
    val controlNeeds = live.offer(model.id)?.controlNeeds
    val scope = rememberCoroutineScope()
    val said = remember(model.id) { androidx.compose.runtime.mutableStateMapOf<String, String?>() }
    Card {
        rows.forEachIndexed { index, (choice, title) ->
            if (index > 0) Hairline(inset = 16.dp)
            val key = choice.request.kind.name + choice.request.display
            val running = choice.running
            val line = when {
                running != null -> PageWords.session(running, here)?.let { words -> if (!running.request.control && controlNeeds != null) "$words. $controlNeeds" else words }
                said[key] != null -> said[key]
                choice.needs != null -> choice.needs
                !model.device.here -> "It can show its screen when it’s back"
                choice.request.display == Request.NEW_DISPLAY -> "Its apps on a screen of their own here, while the phone stays locked"
                controlNeeds != null -> "See ${model.name} here. $controlNeeds"
                computer -> "See ${model.name} here" + if (choice.request.control) " and use it by touch" else ""
                else -> "See ${model.name} here and use it with the mouse and keyboard"
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say(title, look.type.bodyStrong)
                    if (line != null) Say(line, if (running != null) look.type.smallStrong else look.type.small, color = if (running != null) look.colors.accent else look.colors.quiet)
                    // A computer that needs a permission there to be used from here: the person at
                    // it is asked, by its own system, as a page's "Ask on …" does.
                    if (computer && running == null && choice.needs != null && model.device.here) {
                        SmallButton("Ask on ${model.name}", {
                            said[key] = PageWords.askedToAllow(model.name)
                            scope.launch {
                                val sent = runCatching { live.askToAllow(model.id, Kind.COMPUTER).await() }
                                if (sent.isFailure) said[key] = sent.exceptionOrNull()?.message ?: "${model.name} didn’t answer"
                            }
                        }, Modifier.padding(top = 6.dp), small = true)
                    }
                }
                if (running != null) {
                    SmallButton("Stop", { live.stop(running.id) }, height = 44.dp, padding = 20.dp)
                } else {
                    TintButton(if (choice.request.display == Request.NEW_DISPLAY) "Open" else "Show", {
                        said[key] = PageWords.asking(model.name)
                        scope.launch { said[key] = live.begin(model.id, model.name, choice) }
                    }, height = 44.dp, enabled = choice.ready, padding = 20.dp)
                }
            }
        }
    }
}

/**
 * This device's Screen switch, under "Shared with your garden": its screen, an app's sound and,
 * on a computer, its screen to a phone, all together. On a phone, the switch that lets its
 * computers make a separate screen for its apps, which is off at first: apps there get past the
 * lock screen. [first] when it is the card's first row.
 */
@Composable
internal fun ColumnScope.ScreenSwitches(live: Live, self: String, phone: Boolean, first: Boolean) {
    // The switches aren't observable; this counts changes so the rows draw again.
    var changes by remember { mutableIntStateOf(0) }
    val heard = liveChanges(live)
    @Suppress("UNUSED_EXPRESSION") changes
    @Suppress("UNUSED_EXPRESSION") heard
    val on = live.sharing(Kind.SCREEN)
    val needs = live.ownOffer().needs.filterKeys { it in ScreenKinds }.values.firstOrNull()
    if (!first) Hairline(inset = 16.dp)
    SwitchRow(if (phone) Icons.PhoneScreen else Icons.Display, "Screen", if (on && needs != null) needs else PageWords.screenLine(on, self, phone), on, "Share the screen") { want ->
        for (kind in ScreenKinds) live.share(kind, want)
        changes++
    }
    // A computer that needs a permission of its system for a phone to show or use it: asked here.
    if (!phone && on && needs != null) {
        Row(Modifier.fillMaxWidth().padding(start = 46.dp, end = 14.dp, bottom = 12.dp)) {
            SmallButton("Allow…", {
                live.allowHere(Kind.COMPUTER)
                changes++
            }, small = true)
        }
    }
    // A phone whose screen is shown only when started on it: the way to start it.
    val showScreen = LocalPageHost.current?.showScreen
    if (phone && on && showScreen != null) {
        Row(Modifier.fillMaxWidth().padding(start = 46.dp, end = 14.dp, bottom = 12.dp)) {
            SmallButton("Show on a computer…", showScreen, small = true)
        }
    }
    if (phone && on && LocalPageHost.current?.opensAppsApart != false) {
        Hairline(inset = 16.dp)
        SwitchRow(Icons.Lock, "Let my computers open apps here", "Apps opened there get past ${PageWords.whose(self)} lock screen", live.separateAllowed, "Let my computers open apps here") { want ->
            live.separateAllowed = want
            changes++
        }
    }
    if (on) {
        // Using it, not only watching it: off at first, and asked about even when on.
        Hairline(inset = 16.dp)
        val host = LocalPageHost.current
        // What the system here still needs (a phone's accessibility setting), said while it is on.
        val needsHere = host?.controlNeeds()?.takeIf { live.controlAllowed }
        SwitchRow(Icons.Write, "Let my devices use it", needsHere ?: PageWords.controlLine(live.controlAllowed, self, phone), live.controlAllowed, "Let my devices use it") { want ->
            if (want && host != null) {
                // On a phone without its helper, what Android needs is explained and asked for first;
                // it stays off if the person says not now.
                host.controlTurningOn { yes ->
                    if (yes) live.controlAllowed = true
                    changes++
                }
            } else {
                live.controlAllowed = want
                changes++
            }
        }
        if (needsHere != null) {
            Row(Modifier.fillMaxWidth().padding(start = 46.dp, end = 14.dp, bottom = 12.dp)) {
                SmallButton("Turn on…", { host?.controlTurningOn { changes++ } }, small = true)
            }
        }
    }
    // Asked before another device sees or uses this one: every time, or once for each device.
    Hairline(inset = 16.dp)
    val allowed = live.allowedDevices().size
    SwitchRow(Icons.Bell, "Ask every time", PageWords.askLine(live.askEveryTime, allowed), live.askEveryTime, "Ask every time") { want ->
        live.askEveryTime = want
        changes++
    }
    if (!live.askEveryTime && allowed > 0) {
        Row(Modifier.fillMaxWidth().padding(start = 46.dp, end = 14.dp, bottom = 12.dp)) {
            SmallButton("Ask them all again", {
                live.forget(null)
                changes++
            }, small = true)
        }
    }
}

/**
 * The question put to the person at this device before another one sees or uses it (see
 * [Live.questions]): what is asked, whether a yes is remembered, and Don't allow / Allow.
 */
@Composable
fun LiveQuestion(question: dev.opengarden.core.live.Question, self: String, onAnswer: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Say(PageWords.question(question, self), look.type.bodyStrong)
        Say(PageWords.questionLine(question), look.type.small, color = look.colors.quiet)
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
            SmallButton("Don’t allow", { onAnswer(false) }, height = 40.dp, padding = 18.dp)
            TintButton("Allow", { onAnswer(true) }, height = 40.dp)
        }
    }
}

/** Whether this device has a Screen switch to show: it can send a screen, or it was switched off. */
fun Live.hasScreenSwitch(): Boolean {
    val offer = ownOffer()
    return offer.sends.any { it in ScreenKinds } || offer.needs.keys.any { it in ScreenKinds } || !sharing(Kind.SCREEN)
}

@Composable
private fun SwitchRow(icon: ImageVector, title: String, line: String, on: Boolean, says: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, look.colors.quiet, 18.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say(title, look.type.bodyStrong)
            Say(line, look.type.small, color = look.colors.quiet)
        }
        Toggle(on, says, onChange)
    }
}
