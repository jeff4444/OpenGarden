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

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.Output
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Transfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Another device's camera on its page: the Camera tab, beside Photos. It shows only while that
 * device has a camera to offer (CameraChoices.tab), opens a live view at once (a session into
 * Output.PREVIEW, so only small pictures reach this app) and stops it when the tab or the page
 * goes. The drawing is Mac-Phone-Camera.
 */

/** The scrim under words and buttons laid over the picture, and the live dot: the drawing's, in both looks. */
private val Scrim = Color(0x8C111113)
private val LiveDot = Color(0xFF34C759)
private val OverInk = Color(0xFF111113)

/** Opens the Camera tab in place of the tab that was open. */
internal fun PageNavigation.openCamera() {
    stopSelecting()
    viewing = null
    pairing = false
    camera = true
}

/** The tab the Camera tab comes after: Photos, or the last of Overview and Files the page has. */
internal fun cameraAfter(tabs: List<Category>): Category? = tabs.lastOrNull { it == Category.OVERVIEW || it == Category.FILES || it == Category.PHOTOS }

/** Whether [model]'s page has a Camera tab now. */
@Composable
internal fun hasCameraTab(model: DevicePageModel): Boolean {
    val live = LocalLive.current ?: return false
    if (model.device.own) return false
    @Suppress("UNUSED_VARIABLE") val changes = liveChanges(live)
    return CameraChoices.tab(live, model.id) != null
}

/** The Camera tab in a computer's list of tabs, with a dot while that device's camera shows here. */
@Composable
internal fun CameraTabRow(model: DevicePageModel, nav: PageNavigation) {
    if (!hasCameraTab(model)) return
    val live = LocalLive.current ?: return
    val chosen = nav.camera
    val running = live.cameraSessions(model.id).isNotEmpty()
    Pressable(
        { nav.openCamera() },
        RoundedCornerShape(12.dp),
        if (chosen) look.colors.tint else Color.Transparent,
        Modifier.fillMaxWidth().height(40.dp),
        gives = false,
        align = Alignment.CenterStart,
        says = "Camera" + if (running) ", live" else "",
    ) {
        Row(Modifier.padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val ink = if (chosen) look.colors.onTint else look.colors.text
            Icon(Icons.Camera, ink, 18.dp)
            Say("Camera", look.type.item.copy(fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium), Modifier.weight(1f), color = ink)
            if (running) Box(Modifier.padding(end = 6.dp).size(8.dp).clip(CircleShape).background(look.colors.accent))
        }
    }
}

/** The Camera tab among a phone's (or a narrow window's) chips. */
@Composable
internal fun CameraChip(model: DevicePageModel, nav: PageNavigation) {
    if (!hasCameraTab(model)) return
    ChoiceChip("Camera", nav.camera, { nav.openCamera() }, height = 36.dp, big = true)
}

/**
 * The Camera tab. [compact] on a phone, whose photos go to its own gallery; a computer's go to
 * its Downloads.
 */
@Composable
internal fun CameraTab(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    val live = LocalLive.current
    @Suppress("UNUSED_VARIABLE") val changes = liveChanges(live)
    val offer = live?.takeIf { !model.device.own }?.let { CameraChoices.tab(it, model.id) }
    if (live == null || offer == null) {
        // The device has no camera to offer any more: its page goes back to its Overview, as when a tab is switched off there.
        SideEffect { nav.open(Category.OVERVIEW) }
        return
    }
    if (offer is CameraOffer.Ready && model.device.here) {
        LiveCamera(model, live, offer.cameras, compact)
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (!compact) PaneHead("Camera", "On ${model.name}")
        when {
            !model.device.here -> AwayCard(model.name, CameraWords.away())
            offer is CameraOffer.Needs -> CameraNote(offer.words, CameraWords.needsLead(model.name), compact)
            else -> CameraNote(CameraWords.offTitle(model.name), CameraWords.OFF_LEAD, compact)
        }
        // "Use as this computer's camera" left on for this device stays where it can be turned off,
        // though the camera can't show here now. Decided on opening, so it stays once turned off.
        val webcam = LocalWebcam.current
        val armed = remember(model.id, webcam) { webcam?.device == model.id }
        if (armed) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { WebcamSwitch(model, live, null, CameraWords.WEBCAM_NOTHING) }
    }
}

/** Why the camera can't show yet and what to do there, as a tab that needs a permission says it. */
@Composable
private fun CameraNote(title: String, lead: String, compact: Boolean) {
    Box(Modifier.fillMaxWidth().padding(vertical = if (compact) 0.dp else 24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(Modifier.size(56.dp).clip(CircleShape).background(look.colors.tint), contentAlignment = Alignment.Center) {
                Icon(Icons.Camera, look.colors.accent, 24.dp)
            }
            Say(title, look.type.askHeading, Modifier.semantics { heading() }, align = TextAlign.Center)
            Say(lead, look.type.note, color = look.colors.quiet, align = TextAlign.Center)
        }
    }
}

/** The live view and what goes with it: started on opening, stopped on leaving. */
@Composable
private fun LiveCamera(model: DevicePageModel, live: Live, cameras: List<Camera>, compact: Boolean) {
    // Read here, not only in CameraTab: with the same cameras this is skipped when the tab draws
    // again, and the sessions below (the webcam's, and why the tab's own ended) are plain reads.
    @Suppress("UNUSED_VARIABLE") val changes = liveChanges(live)
    val desk = remember(live) { CameraDesk.of(live) }
    val host = LocalPageHost.current
    val scope = rememberCoroutineScope()
    var id by remember(model.id) { mutableStateOf<String?>(null) }
    var failed by remember(model.id) { mutableStateOf<String?>(null) }
    var stopped by remember(model.id) { mutableStateOf(false) }
    var tries by remember(model.id) { mutableIntStateOf(0) }
    // The device's camera already feeds this computer's camera (a call, say): the tab shows that
    // session rather than start one of its own, which would take the camera from the call. When
    // that session ends, the tab's own starts again.
    val feeding = live.cameraSessions(model.id, Output.WEBCAM).firstOrNull()
    LaunchedEffect(model.id, tries, feeding?.id) {
        failed = null
        id = null
        if (stopped || feeding != null) return@LaunchedEffect
        val camera = CameraChoices.first(cameras, desk.last(model.id))
        val asking = live.start(model.id, CameraAsk.preview(camera?.id), CameraAsk.output)
        try {
            id = asking.await()
            desk.started(model.id, camera?.id)
        } catch (e: CancellationException) {
            // Left before the device answered: a session it grants after all is stopped at once.
            asking.thenAccept { live.stop(it) }
            throw e
        } catch (e: Throwable) {
            failed = PageWords.liveFailed(e, model.name)
        }
    }
    // Leaving the tab or the page stops the camera there.
    // The id as this composition saw it: the effect runs later, and the state may have moved on by then.
    val started = id
    DisposableEffect(started) {
        onDispose { if (started != null) live.stop(started) }
    }
    val session = feeding ?: id?.let { sid -> live.sessions.firstOrNull { it.id == sid } }
    val ended = if (feeding != null) null else id?.let { desk.ended(it) }
    val view = session?.takeIf { (feeding != null || !stopped) && ended == null }?.let { desk.view(it) }

    // The small pictures, decoded off the screen's thread, the newest only.
    var picture by remember(model.id) { mutableStateOf<ImageBitmap?>(null) }
    val previewing = view?.session
    DisposableEffect(previewing, host) {
        if (previewing == null || host == null) return@DisposableEffect onDispose {}
        val frames = Frames(scope, host::image) { picture = it }
        val preview = live.preview(previewing) { jpeg ->
            desk.frame(previewing, jpeg)
            frames.offer(jpeg)
        }
        onDispose { preview.close() }
    }

    val current = cameras.firstOrNull { it.id == view?.camera } ?: CameraChoices.first(cameras, desk.last(model.id))
    val format = view?.let { CameraChoices.format(current, session?.request?.video, it.format) }
    val line = CameraWords.line(current, format, model.device.kind)
    val words = when {
        feeding != null -> null
        stopped -> CameraWords.STOPPED
        failed != null -> failed
        ended != null -> ended.ifEmpty { CameraWords.ended(model.name) }
        view == null -> PageWords.asking(model.name)
        else -> null
    }
    val again = stopped || failed != null || ended != null
    val stop: () -> Unit = {
        id?.let(live::stop)
        stopped = true
        picture = null
    }
    val restart: () -> Unit = {
        stopped = false
        picture = null
        tries++
    }
    // "In use as this Mac's camera" while it feeds the webcam; stopping the call's camera from
    // here would surprise, so there is no Stop then.
    val feedingLine = feeding?.let { CameraWords.feeding(host?.here ?: "this computer") }
    val photo = view?.photo
    val photoLine = when (photo?.state) {
        null -> CameraWords.photoLead(compact)
        Shot.State.TAKING -> CameraWords.TAKING
        Shot.State.SAVED -> CameraWords.saved(compact)
        Shot.State.FAILED -> photo?.error?.takeIf { it.isNotBlank() } ?: CameraWords.photoFailed(model.name)
    }
    val take = { view?.let { desk.photo(it, phone = compact) }; Unit }
    val finder: @Composable () -> Unit = {
        Viewfinder(model.name, picture.takeIf { view != null }, view, current, CameraChoices.chips(cameras, current), words, desk)
    }

    if (compact) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            finder()
            (feedingLine ?: line?.takeIf { view != null })?.let { Say(it, look.type.small, Modifier.padding(horizontal = 4.dp), color = look.colors.quiet) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TakePhoto(take, Modifier.weight(1f), enabled = view != null, height = 48.dp)
                if (feeding == null) {
                    if (again) SmallButton("Start again", restart, color = look.colors.card, height = 48.dp)
                    else SmallButton("Stop", stop, color = look.colors.card, height = 48.dp)
                }
            }
            Say(photoLine, look.type.small, Modifier.padding(horizontal = 4.dp), color = look.colors.quiet)
            Shots(model, desk)
        }
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        PaneHead("Camera", feedingLine ?: line.takeIf { view != null } ?: "On ${model.name}") {
            if (feeding == null) {
                if (again) SmallButton("Start again", restart, color = look.colors.card)
                else SmallButton("Stop", stop, color = look.colors.card)
            }
        }
        finder()
        // The switch beside the photo's line where there is room for both, else under it, so the
        // line is never cut short ("Full size, into Downloads").
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val roomy = maxWidth >= 660.dp
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    TakePhoto(take, enabled = view != null)
                    Say(photoLine, look.type.small, Modifier.weight(1f), color = look.colors.quiet, lines = 2)
                    if (roomy) WebcamSwitch(model, live, current?.id)
                }
                if (!roomy) WebcamSwitch(model, live, current?.id)
            }
        }
        Shots(model, desk)
    }
}

/** The main action under the picture: a full-size photo, saved here. */
@Composable
private fun TakePhoto(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, height: androidx.compose.ui.unit.Dp = 52.dp) {
    Pressable(onClick, RoundedCornerShape(height / 2), look.colors.accent, modifier.height(height), enabled = enabled) {
        Row(Modifier.padding(horizontal = 26.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Camera, look.colors.onAccent, 18.dp)
            Say("Take photo", look.type.bodyStrong, color = look.colors.onAccent, lines = 1)
        }
    }
}

/**
 * The live view: the picture (turned as the person turned it), "Live from Pixel 10 Pro", the
 * torch where the camera has one, turning it, and the lens and zoom chips. A tap on the picture
 * focuses there, where the camera can. [words] stand in the picture's place while there is none.
 */
@Composable
private fun Viewfinder(
    device: String,
    picture: ImageBitmap?,
    view: CameraView?,
    current: Camera?,
    chips: List<LensChip>,
    words: String?,
    desk: CameraDesk,
) {
    // A turn by hand, on top of the source's own; gone when the source turns its picture itself
    // (the phone turned) or another session starts.
    var turns by remember(view?.session, view?.rotation) { mutableIntStateOf(0) }
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp)).background(look.colors.ink)
            .semantics { contentDescription = if (view != null) CameraWords.live(device) else words ?: "" },
    ) {
        if (picture != null && view != null) {
            val focus = if (current?.focus == true) { x: Float, y: Float -> desk.focus(view, x, y) } else null
            Picture(picture, turns, focus, Modifier.fillMaxSize())
        }
        if (words != null) {
            Row(Modifier.align(Alignment.Center).padding(24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (view == null && words.endsWith("…")) Box(Modifier.size(8.dp).clip(CircleShape).background(LiveDot))
                Say(words, look.type.note, color = look.colors.onInk, align = TextAlign.Center)
            }
        }
        if (view == null) return@Box
        Row(
            Modifier.align(Alignment.TopStart).padding(16.dp).clip(RoundedCornerShape(10.dp)).background(Scrim).padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(LiveDot))
            Say(CameraWords.live(device), look.type.tinyLabel, color = Color.White, lines = 1)
        }
        Row(Modifier.align(Alignment.TopEnd).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (current?.torch == true) OverButton(Icons.Torch, if (view.torch) "Torch, on" else "Torch", lit = view.torch) { desk.torch(view, !view.torch) }
            OverButton(Icons.Rotate, "Rotate the picture") { turns = (turns + 1) % 4 }
        }
        if (chips.size > 1) {
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp).clip(RoundedCornerShape(20.dp)).background(Scrim).padding(4.dp)
                    .semantics { contentDescription = "Lens" },
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (chip in chips) {
                    val chosen = CameraChoices.chosen(chip, view.camera, view.zoom)
                    Pressable(
                        {
                            if (chip.camera != view.camera) desk.switch(view, chip.camera)
                            chip.zoom?.let { desk.zoom(view, it) }
                        },
                        RoundedCornerShape(16.dp),
                        if (chosen) Color.White else Color.Transparent,
                        Modifier.height(32.dp).widthIn(min = if (chip.zoom != null) 52.dp else 64.dp),
                        gives = false,
                        says = chip.label + if (chosen) ", chosen" else "",
                    ) {
                        Say(chip.label, look.type.label, Modifier.padding(horizontal = 12.dp), color = if (chosen) OverInk else Color.White, lines = 1)
                    }
                }
            }
        }
    }
}

/** A round button laid over the picture: the torch, turning it. */
@Composable
private fun OverButton(icon: androidx.compose.ui.graphics.vector.ImageVector, says: String, lit: Boolean = false, onClick: () -> Unit) {
    Pressable(onClick, CircleShape, if (lit) Color.White else Scrim, Modifier.size(40.dp), says = says) {
        Icon(icon, if (lit) OverInk else Color.White, 18.dp)
    }
}

/**
 * The picture, fitted whole into its box and turned [turns] quarters clockwise. A tap on it hands
 * [onTap] where, as fractions of the picture the source sends (before the turning), and rings
 * the spot for a moment.
 */
@Composable
private fun Picture(picture: ImageBitmap, turns: Int, onTap: ((Float, Float) -> Unit)?, modifier: Modifier) {
    var ring by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(ring) {
        if (ring != null) {
            delay(1200)
            ring = null
        }
    }
    val tap = if (onTap == null) Modifier else Modifier.pointerInput(picture.width, picture.height, turns, onTap) {
        detectTapGestures { at ->
            val shown = fitted(picture, turns, size.toSize())
            if (!shown.contains(at)) return@detectTapGestures
            val u = (at.x - shown.left) / shown.width
            val v = (at.y - shown.top) / shown.height
            val (x, y) = when (turns) {
                1 -> v to 1 - u
                2 -> 1 - u to 1 - v
                3 -> 1 - v to u
                else -> u to v
            }
            ring = at
            onTap(x, y)
        }
    }
    Canvas(modifier.then(tap)) {
        val shown = fitted(picture, turns, size)
        val quarter = turns % 2 == 1
        val width = if (quarter) shown.height else shown.width
        val height = if (quarter) shown.width else shown.height
        rotate(90f * turns, shown.center) {
            drawImage(
                picture,
                dstOffset = IntOffset((shown.center.x - width / 2).roundToInt(), (shown.center.y - height / 2).roundToInt()),
                dstSize = IntSize(width.roundToInt(), height.roundToInt()),
                filterQuality = FilterQuality.Medium,
            )
        }
        ring?.let { drawCircle(Color.White, radius = 28.dp.toPx(), center = it, style = Stroke(1.5.dp.toPx())) }
    }
}

/** Where a picture turned [turns] quarters sits, fitted whole into [room] and centred. */
private fun fitted(picture: ImageBitmap, turns: Int, room: Size): Rect {
    val quarter = turns % 2 == 1
    val width = (if (quarter) picture.height else picture.width).toFloat()
    val height = (if (quarter) picture.width else picture.height).toFloat()
    val scale = min(room.width / width, room.height / height)
    val size = Size(width * scale, height * scale)
    return Rect(Offset((room.width - size.width) / 2, (room.height - size.height) / 2), size)
}

/** "Use as this Mac's camera", where this computer has a [Webcam]: on while this device feeds it. [idle] says why it can't, when it can't. */
@Composable
private fun WebcamSwitch(model: DevicePageModel, live: Live, camera: String?, idle: String? = null) {
    val webcam = LocalWebcam.current ?: return
    val scope = rememberCoroutineScope()
    var changes by remember(webcam) { mutableIntStateOf(0) }
    DisposableEffect(webcam) {
        val listening = webcam.listen { scope.launch { changes++ } }
        onDispose { listening.close() }
    }
    @Suppress("UNUSED_EXPRESSION") changes
    // And when the webcam's session starts or ends, which the webcam itself may not tell.
    @Suppress("UNUSED_VARIABLE") val sessions = liveChanges(live)
    val on = webcam.device == model.id
    val inUse = on && live.cameraSessions(model.id, Output.WEBCAM).isNotEmpty()
    val title = CameraWords.webcamTitle(LocalPageHost.current?.here ?: "this computer")
    Row(
        Modifier.clip(RoundedCornerShape(18.dp)).background(look.colors.card).padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.widthIn(max = 280.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Say(title, look.type.itemStrong, lines = 1)
            val problem = webcam.problem?.takeIf { on && !inUse }
            if (problem != null) Say(problem, look.type.tinyStrong, color = look.colors.danger, lines = 2)
            else if (on && idle != null) Say(idle, look.type.tinyStrong, color = look.colors.quiet, lines = 2)
            else Say(CameraWords.webcamLine(on, inUse, webcam.user, webcam.name), look.type.tinyStrong, color = if (on) look.colors.accent else look.colors.quiet, lines = 1)
        }
        Toggle(on, title, { want ->
            webcam.use(if (want) model.id else null, if (want) camera else null)
            changes++
        })
    }
}

/** "Taken from here today": the photos taken of this device's camera, each opening once it is here. */
@Composable
private fun Shots(model: DevicePageModel, desk: CameraDesk) {
    val shots = desk.shots(model.id).filter { it.state != Shot.State.FAILED }
    if (shots.isEmpty()) return
    val host = LocalPageHost.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupHead("Taken from here today")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (shot in shots) key(shot.id) {
                val thumbnail = shot.thumbnail
                val picture = if (thumbnail != null) rememberPicture("camera-shot:${shot.id}") { CompletableFuture.completedFuture(thumbnail) } else null
                val local = model.transfers.firstOrNull { it.id == shot.transfer && it.state == Transfer.State.DONE }?.local
                val shape = RoundedCornerShape(10.dp)
                val box = Modifier.size(width = 92.dp, height = 60.dp)
                if (local != null && host != null) {
                    Pressable({ host.open(local) }, shape, softColour(shot.id), box, says = CameraWords.shot(shot.at)) {
                        PictureBox(picture, softColour(shot.id), shape, Modifier.fillMaxSize())
                    }
                } else {
                    PictureBox(
                        picture,
                        softColour(shot.id),
                        shape,
                        box.alpha(if (shot.state == Shot.State.TAKING) 0.5f else 1f).semantics { contentDescription = CameraWords.shot(shot.at) },
                    )
                }
            }
        }
    }
}

/**
 * Decodes a live view's pictures as they come, on another thread, always the newest: one that
 * comes while another is decoding replaces any still waiting, so a slow decode never queues.
 */
private class Frames(private val scope: CoroutineScope, private val decode: (ByteArray) -> ImageBitmap?, private val show: (ImageBitmap) -> Unit) {
    private val waiting = AtomicReference<ByteArray?>(null)
    private val busy = AtomicBoolean(false)

    fun offer(jpeg: ByteArray) {
        waiting.set(jpeg)
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (true) {
                    val next = waiting.getAndSet(null) ?: break
                    val image = withContext(Dispatchers.Default) { runCatching { decode(next) }.getOrNull() }
                    if (image != null) show(image)
                }
            } finally {
                busy.set(false)
            }
        }
    }
}
