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

package dev.opengarden.app.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.WindowCompat
import dev.opengarden.app.GardenSurface
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.Offer
import dev.opengarden.helper.HelperLink
import dev.opengarden.helper.HelperState
import dev.opengarden.ui.CameraWindowChoices
import dev.opengarden.ui.CameraWindowFrame
import dev.opengarden.ui.CameraWindowPickScreen
import dev.opengarden.ui.CameraWindowSwitchSheet
import dev.opengarden.ui.CameraWindowWords
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.MainButton
import dev.opengarden.ui.Say
import dev.opengarden.ui.WindowApp
import dev.opengarden.ui.WindowCamera
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.LibrePodsApplication

/**
 * The camera window's screen: first the picker (drawing Phone-Camera-Pick), a camera from the
 * garden and then an app; then the app itself, full screen under the bar that says whose camera
 * it is (drawing Phone-Camera-Window). The app draws straight onto a SurfaceView here and gets its
 * touches and Back from it; Switch changes the camera with the app carrying on, Close ends it all.
 * The window itself is [CameraWindow]'s: going Home leaves it, closing this screen ends it.
 */
class CameraWindowActivity : ComponentActivity() {

    private val camera by lazy { CameraWindow.of(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { GardenSurface { Screen() } }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Gone for good (Close, Back from the picker, swiped out of Recents): so is the window.
        if (isFinishing) camera.close()
    }

    @Composable
    private fun Screen() {
        val state by camera.state.collectAsState()
        val cameras = rememberCameras()
        val apps = rememberApps()
        val prefs = remember { getSharedPreferences(CameraWindow.PREFS, Context.MODE_PRIVATE) }
        var last by remember { mutableStateOf(prefs.getString(CameraWindow.LAST_DEVICE, null) to prefs.getString(CameraWindow.LAST_CAMERA, null)) }
        var note by remember { mutableStateOf<String?>(null) }
        var switching by remember { mutableStateOf(false) }
        val chosen = CameraWindowChoices.chosen(cameras, last.first, last.second)

        LaunchedEffect(state.phase) {
            if (state.phase == CameraWindow.Phase.ENDED) {
                val why = state.why
                camera.forget()
                // The app there closed itself: so does the window. Otherwise the picker says why.
                if (why == null) finish() else note = why
            }
        }
        val inWindow = state.phase == CameraWindow.Phase.OPENING || state.phase == CameraWindow.Phase.OPEN
        val darkGround = LocalLook.current.colors.ground.luminance() < 0.5f
        SideEffect {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !inWindow && !darkGround
                isAppearanceLightNavigationBars = !inWindow && !darkGround
            }
        }
        // The app is using the camera: the screen stays on, as it would for a call.
        val inUse = state.streaming != null
        DisposableEffect(inUse) {
            if (inUse) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { }
        }

        // While an app runs in the window, this window never takes focus from it: the app's
        // keyboard follows focus, and a touch here would take it back to this display and close
        // the keyboard after one key. Touches still come here; Back goes to the app itself.
        val app = state.phase == CameraWindow.Phase.OPEN && state.mode == CameraWindowMode.WINDOW
        DisposableEffect(app) {
            if (app) window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) else window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            onDispose { }
        }

        if (!inWindow) {
            val helper by HelperLink.of(this).state.collectAsState()
            val missing = if (helper is HelperState.Running) null else "This needs OpenGarden’s helper, which isn’t running on this phone now."
            CameraWindowPickScreen(
                cameras = cameras,
                chosen = chosen,
                onChoose = { picked ->
                    last = picked.device to picked.camera.id
                    prefs.edit().putString(CameraWindow.LAST_DEVICE, picked.device).putString(CameraWindow.LAST_CAMERA, picked.camera.id).apply()
                },
                apps = apps,
                onApp = { app ->
                    val with = chosen
                    if (with != null) {
                        note = null
                        prefs.edit().putString(CameraWindow.LAST_DEVICE, with.device).putString(CameraWindow.LAST_CAMERA, with.camera.id).apply()
                        camera.open(with, app.pkg, app.label)
                    }
                },
                onBack = { finish() },
                systemWide = camera.lastMode() == CameraWindowMode.SYSTEM,
                note = note ?: missing,
            )
            return
        }

        val system = state.mode == CameraWindowMode.SYSTEM
        BackHandler {
            when {
                state.phase == CameraWindow.Phase.OPEN && !system -> camera.back()
                else -> camera.close()
            }
        }
        val appName = state.appName ?: "the app"
        val inWindowCamera = state.camera
        CameraWindowFrame(
            title = inWindowCamera?.let(CameraWindowWords::whose).orEmpty(),
            line = state.notice ?: if (system) CameraWindowWords.SYSTEM_LINE else CameraWindowWords.inApp(appName),
            onSwitch = { switching = true },
            onClose = {
                camera.close()
                finish()
            },
            status = if (!system && !state.ready) CameraWindowWords.opening(appName) else null,
        ) {
            if (system) SystemWide(state) else AndroidView(factory = ::surfaceView, modifier = Modifier.fillMaxSize())
        }
        if (switching) {
            CameraWindowSwitchSheet(
                cameras = cameras,
                chosen = cameras.firstOrNull { it.device == inWindowCamera?.device && it.camera.id == inWindowCamera.camera.id },
                onChoose = { picked ->
                    switching = false
                    last = picked.device to picked.camera.id
                    camera.switchTo(picked)
                },
                onDismiss = { switching = false },
            )
        }
    }

    /** Every app lists the camera: nothing to show here but that, and the app to open. */
    @Composable
    private fun SystemWide(state: CameraWindow.State) {
        val look = LocalLook.current
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val whose = state.camera?.let(CameraWindowWords::whose) ?: "The camera"
                Say("$whose is one of this phone’s cameras now, in every app. Choose it in the app’s camera menu.", look.type.body, color = look.colors.onInk, align = TextAlign.Center)
                val pkg = state.app
                if (pkg != null) MainButton("Open ${state.appName ?: "the app"}", {
                    packageManager.getLaunchIntentForPackage(pkg)?.let { runCatching { startActivity(it) } }
                })
            }
        }
    }

    /** The window's surface: the app's display is drawn on it, and its touches go to the app. */
    @SuppressLint("ClickableViewAccessibility")
    private fun surfaceView(context: Context): SurfaceView = SurfaceView(context).apply {
        val dpi = resources.displayMetrics.densityDpi
        holder.addCallback(object : SurfaceHolder.Callback {
            var width = 0
            var height = 0

            override fun surfaceCreated(holder: SurfaceHolder) {}

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                width = w
                height = h
                camera.display(holder.surface, w, h, dpi)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                camera.display(null, width, height, dpi)
            }
        })
        setOnTouchListener { _, event ->
            camera.touch(event)
            true
        }
    }

    /** The cameras of the linked devices that send theirs now, as their offers change. */
    @Composable
    private fun rememberCameras(): List<WindowCamera> {
        val garden = (application as LibrePodsApplication).garden
        val members by garden.state.collectAsState()
        var changes by remember { mutableIntStateOf(0) }
        DisposableEffect(Unit) {
            val listening = runCatching {
                garden.live.listen(object : LiveListener {
                    override fun offerChanged(device: String, offer: Offer?) {
                        runOnUiThread { changes++ }
                    }
                })
            }.getOrNull()
            onDispose { listening?.close() }
        }
        return remember(members, changes) {
            val devices = members.devices.filter { !it.removed && it.id != members.selfId && it.id in members.linked }.map { it.id to it.name }
            CameraWindowChoices.cameras(devices) { runCatching { garden.live.offer(it) }.getOrNull() }
        }
    }

    /** The phone's launcher apps, those that use the camera first. */
    @Composable
    private fun rememberApps(): List<WindowApp> {
        var apps by remember { mutableStateOf(emptyList<WindowApp>()) }
        LaunchedEffect(Unit) { apps = withContext(Dispatchers.IO) { launcherApps() } }
        return apps
    }

    private fun launcherApps(): List<WindowApp> {
        val pm = packageManager
        val found = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val byPackage = LinkedHashMap<String, ResolveInfo>()
        for (info in found) byPackage.putIfAbsent(info.activityInfo.packageName, info)
        val all = byPackage.map { (pkg, info) ->
            CameraWindowApps.App(pkg, runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg), asksForCamera(pm, pkg))
        }
        val side = (52 * resources.displayMetrics.density).toInt()
        return CameraWindowApps.list(all, packageName).map { app ->
            val icon = runCatching { byPackage[app.pkg]?.loadIcon(pm)?.toBitmap(side, side)?.asImageBitmap() }.getOrNull()
            WindowApp(app.pkg, app.label, icon)
        }
    }

    private fun asksForCamera(pm: PackageManager, pkg: String): Boolean = runCatching {
        pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
            .requestedPermissions?.contains(Manifest.permission.CAMERA) == true
    }.getOrDefault(false)
}
