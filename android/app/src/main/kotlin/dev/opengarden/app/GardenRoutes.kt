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

package dev.opengarden.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Invite
import dev.opengarden.core.JoinRequest
import dev.opengarden.core.Member
import dev.opengarden.core.Qr
import dev.opengarden.ui.AddDeviceScreen
import dev.opengarden.ui.MergeScreen
import dev.opengarden.ui.MergeWords
import dev.opengarden.ui.Merging
import dev.opengarden.ui.AddView
import dev.opengarden.helper.HelperLaunch
import dev.opengarden.helper.HelperLink
import dev.opengarden.helper.HelperState
import dev.opengarden.helper.HelperText
import dev.opengarden.ui.ClipboardRows
import dev.opengarden.ui.ClipboardSetupScreen
import dev.opengarden.ui.ClipboardView
import dev.opengarden.ui.Hairline
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.PillButton
import dev.opengarden.ui.Say
import dev.opengarden.ui.HelperStep
import dev.opengarden.ui.AllowRows
import dev.opengarden.ui.AllowScreen
import dev.opengarden.ui.Allowance
import dev.opengarden.ui.ConfirmSheet
import dev.opengarden.ui.DeviceLine
import dev.opengarden.ui.DevicePageScreen
import dev.opengarden.ui.DevicePageView
import dev.opengarden.ui.GardenLook
import dev.opengarden.ui.GardenScreen
import dev.opengarden.ui.GardenView
import dev.opengarden.ui.Lines
import dev.opengarden.app.consent.Disclosures
import dev.opengarden.app.pages.TextsFromHere
import dev.opengarden.app.pages.rememberPhonePageHost
import dev.opengarden.core.pages.Category
import dev.opengarden.ui.LocalDevicePages
import dev.opengarden.ui.LocalLive
import dev.opengarden.ui.LocalPageHost
import dev.opengarden.ui.LocalSharedFolders
import dev.opengarden.ui.LocalSharing
import dev.opengarden.ui.rememberPageNavigation
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.ScanScreen
import dev.opengarden.ui.Scanning
import dev.opengarden.ui.Section
import dev.opengarden.ui.Step
import dev.opengarden.ui.WelcomeScreen
import dev.opengarden.ui.Wording
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.PixelBudsDevice
import me.kavishdevar.librepods.core.devices.PixelBudsMetadata
import me.kavishdevar.librepods.core.devices.PixelBudsState
import me.kavishdevar.librepods.data.app.NightTheme

// Inter holds every weight in one file; each weight the design uses is asked for by number.
private val inter = FontFamily(
    listOf(400, 500, 600, 700).map { weight ->
        Font(R.font.inter, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))
    },
)

private val Context.app get() = applicationContext as LibrePodsApplication

/**
 * OpenGarden's own screens, in its look, light or dark as the app is set. Every one of them stands
 * on this, so this is also where the device pages reach the garden ([LocalDevicePages],
 * [LocalSharing]): the shared screens read them and never touch the garden themselves.
 */
@Composable
fun GardenSurface(content: @Composable () -> Unit) {
    val app = LocalContext.current.app
    val settings by app.appDataRepository.settings.collectAsState()
    val dark = when (settings.nightMode) {
        NightTheme.Dark -> true
        NightTheme.Light -> false
        NightTheme.System -> isSystemInDarkTheme()
    }
    CompositionLocalProvider(
        LocalDevicePages provides app.garden.services.pages,
        LocalSharing provides app.garden.services.sharing,
        LocalSharedFolders provides app.garden.pages.files.folders,
        LocalLive provides app.garden.live,
        LocalPageHost provides rememberPhonePageHost(),
    ) {
        GardenLook(font = inter, dark = dark, pictures = PhonePictures, content = content)
    }
}

/** The steps a phone goes through when it joins. One more comes with the shared clipboard. */
private val SCAN_STEP = Step(1, 3)
private val ALLOW_STEP = Step(2, 3)
private val CLIPBOARD_STEP = Step(3, 3)
/** Developer options that are back this soon after being opened closed themselves: they are switched off. */
private const val BOUNCED_WITHIN_MS = 1_200L

@Composable
fun WelcomeRoute(onStarted: () -> Unit, onJoin: () -> Unit) {
    val host = LocalContext.current.app.garden
    val scope = rememberCoroutineScope()
    var starting by remember { mutableStateOf(false) }
    GardenSurface {
        WelcomeScreen(
            onStart = {
                if (!starting) {
                    starting = true
                    scope.launch {
                        host.start()
                        onStarted()
                    }
                }
            },
            onJoin = onJoin,
        )
    }
}

/**
 * What scanning a code needs: the camera, and (from Android 17) leave to reach devices on the local
 * network, since the code is acted on at once, over Wi-Fi. Asked together before scanning: asked
 * only later, in setup's "Nearby devices", a new phone's join couldn't reach the device whose code
 * it read, and went back to scanning without a word.
 */
private val scanNeeds = listOfNotNull(
    Manifest.permission.CAMERA,
    Manifest.permission.ACCESS_LOCAL_NETWORK.takeIf { Build.VERSION.SDK_INT >= 37 },
)

/** A new phone scanning the code on a device that's already in the garden. */
@Composable
fun JoinScanRoute(onJoined: () -> Unit, onBack: () -> Unit) {
    val host = LocalContext.current.app.garden
    val scope = rememberCoroutineScope()
    val camera = rememberAsk(scanNeeds)
    var scanning by remember { mutableStateOf<Scanning>(Scanning.Looking) }
    Forgetting(scanning) { scanning = Scanning.Looking }
    GardenSurface {
        ScanScreen(
            step = SCAN_STEP,
            title = "Scan the code",
            how = "On a device that’s already in your garden, open OpenGarden and tap Add a device.",
            cameraAllowed = camera.granted,
            onAllowCamera = camera.ask,
            scanning = scanning,
            alsoNetwork = scanNeeds.size > 1,
            onFix = { scanning = Scanning.Looking },
            onBack = onBack,
        ) { modifier ->
            CodeCamera(modifier) { text ->
                if (scanning is Scanning.Working) return@CodeCamera
                val invite = Invite.decode(text)
                scanning = when {
                    invite != null -> {
                        scope.launch {
                            // An invite is good once, while it is shown, from a device on this network.
                            val joined = runCatching { host.join(invite) }
                            if (joined.isSuccess) onJoined()
                            else scanning = Scanning.Problem("Couldn’t reach ${invite.fromName}. Keep its code on screen, check both are on the same Wi-Fi, and scan it again.")
                        }
                        Scanning.Working("Joining your garden…")
                    }
                    JoinRequest.decode(text) != null -> Scanning.Problem("That code is from a device that wants to join a garden. Scan the one on a device that’s already in yours.")
                    else -> Scanning.Problem("That isn’t an OpenGarden code.")
                }
            }
        }
    }
}

/**
 * A phone in the garden scanning the code a Mac or a PC shows, to let it in; or another garden's
 * code, to ask the person whether to merge the two gardens.
 */
@Composable
fun MacScanRoute(onDone: () -> Unit, onBack: () -> Unit) {
    val host = LocalContext.current.app.garden
    val state by host.state.collectAsState()
    val scope = rememberCoroutineScope()
    val camera = rememberAsk(scanNeeds)
    var scanning by remember { mutableStateOf<Scanning>(Scanning.Looking) }
    // Another garden's code, and what it showed of its devices: the person is asked.
    var other by remember { mutableStateOf<Pair<Invite, List<DeviceRecord>>?>(null) }
    var merging by remember { mutableStateOf<Merging>(Merging.Asking) }
    Forgetting(scanning) { scanning = Scanning.Looking }
    GardenSurface {
        val asking = other
        if (asking != null) {
            val (invite, theirs) = asking
            BackHandler { other = null }
            MergeScreen(
                here = "this phone",
                other = invite.fromName,
                yours = state.devices,
                theirs = theirs,
                behind = MergeWords.behind(state.devices, state.selfId),
                merging = merging,
                onMerge = {
                    merging = Merging.Working
                    scope.launch {
                        merging = try {
                            host.merge(invite)
                            onDone()
                            Merging.Asking
                        } catch (e: Exception) {
                            Merging.Problem(MergeWords.couldNotReach(invite.fromName))
                        }
                    }
                },
                onKeepApart = {
                    other = null
                    merging = Merging.Asking
                    scanning = Scanning.Looking
                },
            )
            return@GardenSurface
        }
        ScanScreen(
            step = null,
            title = "Scan the code",
            how = "Open OpenGarden on the Mac or PC and point this phone at its code. To merge another garden with this one, point it at the code a phone there shows.",
            cameraAllowed = camera.granted,
            onAllowCamera = camera.ask,
            scanning = scanning,
            alsoNetwork = scanNeeds.size > 1,
            onFix = { scanning = Scanning.Looking },
            onBack = onBack,
        ) { modifier ->
            CodeCamera(modifier) { text ->
                // A problem with a way out stays until the person takes it.
                if (scanning is Scanning.Working || (scanning as? Scanning.Problem)?.fix != null) return@CodeCamera
                val request = JoinRequest.decode(text)
                val invite = Invite.decode(text)
                scanning = when {
                    request != null -> {
                        scope.launch {
                            scanning = try {
                                host.admit(request)
                                onDone()
                                Scanning.Working("${request.device.name} is in your garden.")
                            } catch (e: dev.opengarden.core.Join.TooOldException) {
                                Scanning.Problem("${request.device.name} runs an older version of OpenGarden. Update it, then show its code again.", fix = "Try again")
                            } catch (e: Exception) {
                                Scanning.Problem("Couldn’t reach ${request.device.name}. Check that it’s on the same Wi-Fi as this phone, then try again.", fix = "Try again")
                            }
                        }
                        Scanning.Working("Letting ${request.device.name} in…")
                    }
                    // Another garden's code: first a look at its devices, then the person is asked.
                    invite != null && invite.oneTime -> {
                        scope.launch {
                            scanning = try {
                                val preview = host.peek(invite)
                                if (preview.gardenId != null && preview.gardenId == host.gardenId) {
                                    Scanning.Problem(MergeWords.sameGarden(invite.fromName))
                                } else {
                                    other = invite to preview.devices
                                    Scanning.Looking
                                }
                            } catch (e: Exception) {
                                Scanning.Problem(MergeWords.couldNotReach(invite.fromName), fix = "Try again")
                            }
                        }
                        Scanning.Working("Looking at ${invite.fromName}’s garden…")
                    }
                    invite != null -> Scanning.Problem(MergeWords.older(invite.fromName))
                    else -> Scanning.Problem("That isn’t an OpenGarden code.")
                }
            }
        }
    }
}

/** A passing problem (the wrong kind of code) clears by itself once the code is out of view. */
@Composable
private fun Forgetting(scanning: Scanning, clear: () -> Unit) {
    LaunchedEffect(scanning) {
        if (scanning is Scanning.Problem && scanning.fix == null) {
            delay(4_000)
            clear()
        }
    }
}

/**
 * "Allow what it needs", after starting or joining a garden. [joined] says which, for the news at
 * the top. Under it, what the phone could share with the garden, each shared only if the person
 * chooses, after being told what it reads.
 */
@Composable
fun AllowRoute(joined: Boolean, onDone: () -> Unit) {
    val host = LocalContext.current.app.garden
    val state by host.state.collectAsState()
    val (allowances, nearby) = rememberAllowances()
    val shares = rememberShares()
    LaunchedEffect(nearby) { if (nearby) host.allowed() }

    val others = state.devices.filter { it.id != state.selfId }
    val welcome = if (joined) {
        "You’re in. This phone joined your garden." to when {
            others.isNotEmpty() -> "It already knows ${Wording.knows(others)}."
            nearby -> "Looking for your other devices…"
            else -> "Allow nearby devices and it finds your other devices."
        }
    } else {
        "Your garden is ready." to "This phone is its first device."
    }
    GardenSurface {
        AllowScreen(
            step = if (joined) ALLOW_STEP else null,
            welcome = welcome,
            allowances = allowances,
            canContinue = nearby,
            hint = if (nearby) "You can change any of these later on this phone’s page." else "Nearby devices is needed to go on.",
            onContinue = onDone,
            onBack = null,
            shared = shares,
        )
    }
}

/**
 * "Share what you copy": the one-time step that starts the phone's background clipboard. The
 * person turns on Wireless debugging and types its pairing code into a notification; this
 * screen says how, and what has happened so far.
 */
@Composable
fun ClipboardSetupRoute(inSetup: Boolean, joined: Boolean, onDone: () -> Unit, onBack: (() -> Unit)?) {
    val context = LocalContext.current
    val helper = context.app.garden.helper
    val state by helper.state.collectAsState()
    // The code is typed into a notification, so notifications come first.
    val notifications = rememberAsk(listOf(Manifest.permission.POST_NOTIFICATIONS))
    var begun by remember { mutableStateOf(false) }
    // Developer options are off on a phone that has never used them, and the step can't begin
    // without them. Android can't be asked: a Pixel on Android 17 with them on tells an app they
    // are off. So this goes by what happens. The button opens Developer options; if that screen
    // closes itself at once (it does when they are off), the step says so and offers About phone.
    var developerOptionsOff by remember { mutableStateOf(false) }
    var openedAt by remember { mutableLongStateOf(0L) }
    var coveredSince by remember { mutableStateOf(false) }
    var sentToAbout by remember { mutableStateOf(false) }
    // A screen that really opened covers this one, which is then stopped; one that closes itself at once doesn't.
    LifecycleStartEffect(Unit) {
        onStopOrDispose { coveredSince = true }
    }
    LifecycleResumeEffect(Unit) {
        if (openedAt != 0L) {
            val since = SystemClock.elapsedRealtime() - openedAt
            developerOptionsOff = !coveredSince || since < BOUNCED_WITHIN_MS
            Log.i("OpenGarden", "developer options: back after $since ms, ${if (coveredSince) "having been covered" else "never covered"}; taken to be ${if (developerOptionsOff) "off" else "on"}")
        } else if (sentToAbout) {
            // Back from About phone: taken to be on now. If they aren't, opening them closes again and says so.
            developerOptionsOff = false
        }
        openedAt = 0L
        sentToAbout = false
        onPauseOrDispose {}
    }
    fun begin() {
        helper.startPairing()
        coveredSince = false
        openedAt = SystemClock.elapsedRealtime()
        HelperLink.openDeveloperOptions(context)
    }
    // Asked to begin before notifications were allowed: begin as soon as they are.
    LaunchedEffect(notifications.granted, begun) {
        if (begun && notifications.granted) {
            begun = false
            begin()
        }
    }
    val at = when (val now = state) {
        HelperState.NotSetUp -> HelperStep.ToDo
        HelperState.WaitingForCode -> HelperStep.WaitingForCode
        HelperState.Pairing -> HelperStep.Working("Pairing with this phone…")
        HelperState.Starting -> HelperStep.Working("Starting…")
        is HelperState.Running -> HelperStep.Done
        is HelperState.Failed -> HelperStep.Problem(now.message)
        is HelperState.Stopped -> HelperStep.Problem(now.reason ?: "It isn’t running. Open Developer options and make sure Wireless debugging is on.")
    }
    GardenSurface {
        ClipboardSetupScreen(
            step = CLIPBOARD_STEP.takeIf { inSetup && joined },
            at = at,
            onBegin = {
                when {
                    developerOptionsOff -> {
                        sentToAbout = true
                        runCatching { context.startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
                            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
                    }
                    notifications.granted -> begin()
                    else -> {
                        begun = true
                        notifications.ask()
                    }
                }
            },
            onSkip = onDone,
            onDone = onDone,
            onBack = onBack,
            developerOptionsOff = developerOptionsOff,
        )
    }
}

/**
 * What this phone's page says about its shared clipboard, from where the background step has got
 * to. Copies from the other devices arrive whether or not the helper runs; without it, what is
 * copied here goes when the person sends it (Send clipboard, below the row).
 */
@Composable
private fun rememberClipboardView(state: Member.State): ClipboardView {
    val host = LocalContext.current.app.garden
    val helper by host.helper.state.collectAsState()
    val share by host.shareClipboard.collectAsState()
    // No helper in this build: nothing to set up, only the switch.
    if (!HelperLaunch.AVAILABLE) {
        return if (share) ClipboardView(on = true, line = "Copies from your other devices arrive here. Send clipboard sends this phone’s.")
        else ClipboardView(on = false, line = "Off. Nothing is shared either way.")
    }
    return when (val now = helper) {
        HelperState.NotSetUp -> ClipboardView(on = null, line = "Copies from your other devices arrive here. Set up once to share yours as you copy.", action = "Set up")
        HelperState.WaitingForCode, HelperState.Pairing, HelperState.Starting -> ClipboardView(on = null, line = "Setting up…")
        is HelperState.Running -> {
            val sharing by host.sharingWith.collectAsState()
            val with = state.linked.filter { it in sharing }.mapNotNull { id -> state.devices.firstOrNull { it.id == id }?.name }.sorted()
            // A nearby device that isn't sharing is said, so a copy that doesn't arrive there is no mystery.
            val waiting = Wording.notSharing(state.devices.filter { it.id in state.linked && it.id !in sharing && it.kind != DeviceKind.EARBUDS })
            if (share) ClipboardView(on = true, line = if (with.isEmpty() && waiting != null) waiting else Wording.sharedWith(with), live = with.isNotEmpty())
            else ClipboardView(on = false, line = "Off. What you copy stays on this phone.")
        }
        is HelperState.Failed -> ClipboardView(on = null, line = "Not set up. Copies from your other devices still arrive.", problem = now.message, action = "Set up again")
        is HelperState.Stopped -> ClipboardView(
            on = null,
            line = "Not running. Copies from your other devices still arrive.",
            problem = now.reason ?: "It stopped. It starts again by itself when it can; Reconnect tries now.",
            // A key the phone no longer accepts can't reconnect: only pairing again helps.
            action = if (now.reason == HelperText.STOPPED_KEY_REFUSED) "Set up again" else "Reconnect",
        )
    }
}

/** "Share hand-off log": what hand-off did here and why, for a bug report (no names, nothing played). */
@Composable
private fun HandoffLogRow() {
    val context = LocalContext.current
    val look = LocalLook.current
    Section("Moving between your devices") {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say("Hand-off log", look.type.bodyStrong)
                Say("What this phone did with them and why, to send with a bug report. No names, nothing played.", look.type.small, color = look.colors.quiet)
            }
            PillButton("Share", { HandoffLogShare.share(context) }, strong = false)
        }
    }
}

/**
 * Without the helper, what is copied on this phone goes when the person sends it: Android lets an
 * app read the clipboard only while it is in front. Also in the notification and Quick Settings.
 */
@Composable
private fun SendClipboardRow() {
    val context = LocalContext.current
    val host = context.app.garden
    val helper by host.helper.state.collectAsState()
    val share by host.shareClipboard.collectAsState()
    if (!share || helper is HelperState.Running) return
    val look = LocalLook.current
    var tile by remember { mutableStateOf(SendClipboardTile.isAdded(context)) }
    Hairline(inset = 16.dp)
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say("Send what you copied", look.type.bodyStrong)
            Say("Android lets an app read what you copy only when you ask. Or select text and choose Copy to your devices.", look.type.small, color = look.colors.quiet)
        }
        PillButton("Send clipboard", { context.startActivity(SendClipboard.intent(context)) }, strong = true)
    }
    if (!tile) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Say("Keep Send clipboard a swipe away, in Quick Settings.", look.type.small, color = look.colors.quiet, modifier = Modifier.weight(1f))
            PillButton("Add to Quick Settings", { SendClipboardTile.ask(context) { tile = it } }, strong = false)
        }
    }
}

/** A permission the person is asked for: whether they've said yes, and the asking. */
private class Asking(val granted: Boolean, val ask: () -> Unit)

/**
 * Asks for [permissions] together. Android stops showing its question after two refusals and the
 * request then comes straight back; when that happens this opens the app's page in Settings,
 * which is where the person can still say yes.
 */
@Composable
private fun rememberAsk(permissions: List<String>): Asking {
    val context = LocalContext.current
    var askedAt by remember { mutableLongStateOf(0L) }
    val state = rememberMultiplePermissionsState(permissions) { result ->
        val refusedAtOnce = result.values.any { !it } && SystemClock.elapsedRealtime() - askedAt < 400
        if (refusedAtOnce) {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
        }
    }
    return Asking(state.allPermissionsGranted) {
        askedAt = SystemClock.elapsedRealtime()
        state.launchMultiplePermissionRequest()
    }
}

/** Everything this phone has to be asked for, and whether the one it can't do without is allowed. */
@Composable
private fun rememberAllowances(): Pair<List<Allowance>, Boolean> {
    val context = LocalContext.current
    val nearby = rememberAsk(
        listOfNotNull(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            // From Android 17, reaching the garden's other devices over Wi-Fi is asked for too.
            Manifest.permission.ACCESS_LOCAL_NETWORK.takeIf { Build.VERSION.SDK_INT >= 37 },
        ),
    )
    val notifications = rememberAsk(listOf(Manifest.permission.POST_NOTIFICATIONS))
    val calls = rememberAsk(listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS))
    var overlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    // That one is allowed on a system screen; look again on the way back from it.
    LifecycleResumeEffect(Unit) {
        overlay = Settings.canDrawOverlays(context)
        onPauseOrDispose {}
    }
    val list = listOf(
        Allowance("Nearby devices", "To find and connect your earbuds and your other devices", nearby.granted, nearby.ask),
        Allowance("Notifications", "To show battery and where your earbuds are", notifications.granted, notifications.ask),
        Allowance("Phone calls", "So your earbuds can answer, and never move mid-call", calls.granted, calls.ask),
        Allowance("Show over other apps", "For the card that appears when you open your earbuds’ case", overlay) {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri()))
        },
    )
    return list to nearby.granted
}

/** What setup offers to share, in the order the phone's page lists them, with what each lets the others do. */
private val SHARES = listOf(
    Category.FILES to ("Files" to "Browse and copy this phone’s files from your other devices"),
    Category.PHOTOS to ("Photos" to "See and save your photos from your other devices"),
    Category.CONTACTS to ("Contacts" to "Look people up from your other devices"),
    Category.NOTIFICATIONS to ("Notifications" to "See and answer this phone’s notifications elsewhere"),
    Category.MESSAGES to ("Messages" to "Read and send your texts from your other devices"),
)

/**
 * What this phone could share with the garden, as setup lists it: each one's Share shows what it
 * reads and where it goes, then Android's question. Done once it is shared and allowed.
 */
@Composable
private fun rememberShares(): List<Allowance> {
    val context = LocalContext.current
    val garden = context.app.garden
    // Shared and allowed on screens of their own: looked at again on the way back.
    var looked by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        looked++
        onPauseOrDispose {}
    }
    @Suppress("UNUSED_EXPRESSION") looked
    val sharing = garden.services.sharing
    return SHARES.filter { (category, _) -> category in sharing.offerable }.map { (category, words) ->
        val shared = sharing.shared(category)
        Allowance(words.first, words.second, shared && garden.pages.asker.ready(category), if (shared) "Allow" else "Share") {
            Disclosures.share(context, category) { looked++ }
        }
    }
}

/** Earbuds paired with this phone, as the garden screen needs them: what they are and what they're doing. */
private class LocalEarbuds(val info: Member.Earbuds, val connection: ConnectionState, val live: String?, val detail: String?)

@Composable
private fun localEarbuds(device: Device<*, *, *>): LocalEarbuds {
    val connection by device.connectionState.collectAsState()
    val state by device.state.collectAsState()
    val metadata by device.metadata.collectAsState()

    var model = ""
    var details = emptyMap<String, String>()
    var battery = emptySet<Battery>()
    var where: String? = null
    when (device) {
        is AppleDevice -> {
            val known = (metadata as AppleMetadata).model
            if (known != AirPodsModel.UNKNOWN) model = AirPodsSpecs.getSpec(known).name
            battery = (state as AppleState).battery
            details = airPodsKeys(state as AppleState)
        }
        is PixelBudsDevice -> {
            val meta = metadata as PixelBudsMetadata
            model = meta.modelName
            meta.sku?.let { details = mapOf("colour" to it.toString()) }
            val buds = state as PixelBudsState
            battery = buds.battery
            if (buds.bothInCase) where = "In their case"
        }
    }
    fun level(component: BatteryComponent) = battery.firstOrNull { it.component == component && it.status != BatteryStatus.DISCONNECTED }?.level
    val levels = Wording.battery(level(BatteryComponent.LEFT), level(BatteryComponent.RIGHT), level(BatteryComponent.CASE), level(BatteryComponent.HEADSET))
    val live = when (connection) {
        ConnectionState.CONNECTED -> "On this phone"
        ConnectionState.CONNECTING -> "Connecting…"
        else -> null
    }
    val detail = listOfNotNull(where, levels).joinToString(" · ").ifEmpty { if (live == null) "Not connected" else null }
    return LocalEarbuds(Member.Earbuds(device.macAddress.value, metadata.name, model, details), connection, live, detail)
}

@Composable
private fun allLocalEarbuds(devices: Map<MacAddress, Device<*, *, *>>): Map<String, LocalEarbuds> =
    devices.values.associate { device -> key(device.macAddress.value) { device.macAddress.value to localEarbuds(device) } }

private fun earbudsLine(record: DeviceRecord?, mine: LocalEarbuds?, state: Member.State): DeviceLine =
    if (mine != null) DeviceLine(mine.info.address, PictureOf(DeviceKind.EARBUDS, mine.info.model, mine.info.details), mine.info.name, mine.live, mine.detail)
    else Lines.earbudsElsewhere(record!!, state)

/** Home. [devices] are the earbuds this phone is paired with, from the earbuds service. */
@Composable
fun GardenRoute(
    devices: Map<MacAddress, Device<*, *, *>>,
    onSettings: () -> Unit,
    onEarbudsPage: (MacAddress) -> Unit,
    onDevice: (String) -> Unit,
    onAdd: () -> Unit,
) {
    val host = LocalContext.current.app.garden
    val state by host.state.collectAsState()
    val local = allLocalEarbuds(devices)

    // Whatever earbuds this phone knows belong in the garden.
    val described = local.values.map { it.info }
    LaunchedEffect(described, state.inGarden) { host.earbuds(described) }

    val records = state.devices.filter { it.kind == DeviceKind.EARBUDS }.associateBy { it.id }
    val earbuds = (records.keys + local.keys).map { id -> earbudsLine(records[id], local[id], state) }.sortedBy { it.name.lowercase() }
    val members = Lines.members(state)
    // The one-time clipboard step is optional and easy to miss (a phone updated from an earlier
    // build was never shown it): until it is done, this phone's own row says so.
    val helper by host.helper.state.collectAsState()
    val toDo = if (!HelperLaunch.AVAILABLE) null else when (helper) {
        is HelperState.Running, HelperState.Starting -> null
        HelperState.NotSetUp, HelperState.WaitingForCode, HelperState.Pairing, is HelperState.Failed -> "Clipboard not set up"
        is HelperState.Stopped -> "Clipboard not running"
    }

    GardenSurface {
        GardenScreen(
            view = GardenView(Wording.summary(earbuds.size + members.size, Lines.away(state), why = Lines.awayWhy(state)), earbuds, members.map { Lines.member(it, state, toDo) }),
            onSettings = onSettings,
            onDevice = { id ->
                if (local[id]?.connection == ConnectionState.CONNECTED) onEarbudsPage(MacAddress(id)) else onDevice(id)
            },
            onAdd = onAdd,
        )
    }
}

/** A device's page, for anything that doesn't have a fuller one of its own yet. */
@Composable
fun DevicePageRoute(
    id: String,
    devices: Map<MacAddress, Device<*, *, *>>,
    onBack: () -> Unit,
    onEarbudsPage: (MacAddress) -> Unit,
    onLeft: () -> Unit,
    onClipboardSetup: () -> Unit,
) {
    val context = LocalContext.current
    val host = context.app.garden
    val state by host.state.collectAsState()
    val scope = rememberCoroutineScope()
    val local = allLocalEarbuds(devices)[id]
    val record = state.devices.firstOrNull { it.id == id }
    var confirming by remember { mutableStateOf(false) }
    // The last try to connect these earbuds didn't reach them.
    var unreachable by remember { mutableStateOf(false) }

    if (record == null && local == null) {
        // It was removed while this page was open.
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val own = id == state.selfId
    val isEarbuds = local != null || record?.kind == DeviceKind.EARBUDS

    // Earbuds that connect while their page is open have a fuller page to go to.
    LaunchedEffect(local?.connection) { if (local?.connection == ConnectionState.CONNECTED) onEarbudsPage(MacAddress(id)) }

    val view = when {
        isEarbuds -> {
            val line = earbudsLine(record, local, state)
            DevicePageView(
                kind = Wording.kind(DeviceKind.EARBUDS),
                picture = line.picture,
                name = line.name,
                live = line.live,
                detail = line.detail,
                action = (if (unreachable) "Try again" else "Connect to this phone").takeIf { local != null && local.connection != ConnectionState.CONNECTING },
                problem = "Couldn’t reach them. Open their case, or put them in, next to this phone, then try again."
                    .takeIf { unreachable && local?.connection != ConnectionState.CONNECTING },
                note = "To use them with this phone, pair them in this phone’s Bluetooth settings.".takeIf { local == null },
            )
        }
        else -> Lines.memberPage(record!!, state)
    }

    // Back inside another device's page (a conversation, a folder, a photo) goes back there first.
    val navigation = rememberPageNavigation(id)
    BackHandler(navigation.canGoBack) { navigation.back() }

    GardenSurface {
        DevicePageScreen(
            view = view,
            onBack = onBack,
            navigation = navigation,
            onAction = {
                devices[MacAddress(id)]?.let { device ->
                    unreachable = false
                    // Waits for Bluetooth, which gives up after about five seconds if they don't answer.
                    CoroutineScope(Dispatchers.IO).launch { unreachable = !device.connectByUser() }
                }
            },
            onRemove = { confirming = true },
        ) {
            if (own) {
                val clipboard = rememberClipboardView(state)
                Section("Clipboard") {
                    ClipboardRows(
                        clipboard,
                        onChange = host::setShareClipboard,
                        // "Reconnect" tries with the pairing this phone already has; anything else is the setup step.
                        onAction = { if (clipboard.action == "Reconnect") host.helper.reconnect() else onClipboardSetup() },
                    )
                    SendClipboardRow()
                }
                val (allowances, nearby) = rememberAllowances()
                LaunchedEffect(nearby) { if (nearby) host.allowed() }
                Section("What this phone allows") { AllowRows(allowances) }
            } else if (!isEarbuds && record != null) {
                TextsFromHere(id, record.name)
            } else if (isEarbuds && local != null) {
                // Here too, not only on their fuller page: that page opens only while they're
                // connected to this phone, and the log is wanted most when they didn't come.
                HandoffLogRow()
            }
        }
        if (confirming && record != null) {
            if (own) {
                ConfirmSheet(
                    title = "Leave your garden?",
                    body = "This phone forgets the garden, and your other devices stop seeing it. Your earbuds stay paired with this phone. You can join again with one scan.",
                    yes = "Leave",
                    onYes = {
                        confirming = false
                        scope.launch {
                            host.leave()
                            onLeft()
                        }
                    },
                    onNo = { confirming = false },
                )
            } else {
                ConfirmSheet(
                    title = "Remove ${record.name}?",
                    body = "It leaves your garden the next time it’s connected, and stops sharing with your other devices. It can join again with one scan.",
                    yes = "Remove",
                    onYes = {
                        confirming = false
                        scope.launch {
                            host.remove(id)
                            onBack()
                        }
                    },
                    onNo = { confirming = false },
                )
            }
        }
    }
}

/** Adding a device: this phone shows its code, bright and (in a release build) kept out of screenshots. */
@Composable
fun AddDeviceRoute(onClose: () -> Unit, onScanMac: () -> Unit) {
    val context = LocalContext.current
    val host = context.app.garden
    val state by host.state.collectAsState()

    // The code holds this phone's address, which changes with the network it is on. Null until
    // asked once; empty when the phone has no address to give.
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            text = host.invite() ?: ""
            delay(3_000)
        }
    }
    val code = remember(text) { text?.takeIf { it.isNotEmpty() }?.let(Qr::encode) }

    // Who was here when the screen opened, to notice who joins while it is.
    val before = remember { state.devices.map { it.id }.toSet() }
    val joined = state.devices.firstOrNull { it.id !in before && it.kind != DeviceKind.EARBUDS }?.name

    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        val brightness = window?.attributes?.screenBrightness
        window?.attributes = window?.attributes?.apply { screenBrightness = 1f }
        // The code is the key to the garden: keep it out of screenshots and the recent-apps picture.
        if (!BuildConfig.DEBUG) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.attributes = window?.attributes?.apply { screenBrightness = brightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    GardenSurface {
        AddDeviceScreen(
            view = AddView(
                code = code,
                problem = "Connect this phone to Wi-Fi to add a device. The two need to be on the same network.".takeIf { text == "" },
                joined = joined,
            ),
            onClose = onClose,
            onScanMac = onScanMac,
            onPairEarbuds = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
        )
    }
}
