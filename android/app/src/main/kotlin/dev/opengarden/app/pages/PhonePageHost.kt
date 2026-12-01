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

package dev.opengarden.app.pages

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Environment
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import dev.opengarden.app.consent.Disclosure
import dev.opengarden.app.consent.Disclosures
import dev.opengarden.app.consent.componentActivity
import dev.opengarden.core.pages.Category
import dev.opengarden.ui.PageHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.LibrePodsApplication
import java.io.File

/**
 * What the device pages need of the phone itself (ui's [PageHost]): decoding a picture, opening a
 * copy with the app that opens it here, and the picker behind "Send to this Mac". What the
 * picker gives is copied into the app's own folder first, as from the share sheet: its
 * permission to read it ends with the screen, and the copy may wait for a device that's away.
 *
 * Before anything private is shared from here (a category, the camera), the person is told what
 * it reads and where it goes ([dev.opengarden.app.consent.Disclosure]), and only then is Android asked.
 */
@Composable
fun rememberPhonePageHost(): PageHost {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Who asked for the picker, until it answers.
    val asking = remember { arrayOfNulls<(List<File>) -> Unit>(1) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val then = asking[0] ?: return@rememberLauncherForActivityResult
        asking[0] = null
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val garden = (context.applicationContext as LibrePodsApplication).garden
            val files = withContext(Dispatchers.IO) { garden.shareCopies.copy(uris.map { Shared.Stream(it) }, context.contentResolver) }
            if (files.isNotEmpty()) then(files)
        }
    }
    return remember(picker) {
        object : PageHost {
            override val here = "this phone"

            override fun cameraTurningOn(then: (Boolean) -> Unit) {
                val activity = context.componentActivity() ?: return then(false)
                Disclosures.show(activity, Disclosure.CAMERA) { agreed ->
                    if (agreed) dev.opengarden.app.camera.AppCamera.ensurePermission(activity, then) else then(false)
                }
            }

            override val asksBeforeSharing = true

            override fun sharingTurningOn(category: Category, then: (Boolean) -> Unit) = Disclosures.share(context, category, then)

            override val keepsPhotoPlaces: Boolean
                get() = (context.applicationContext as LibrePodsApplication).garden.pages.photos.keepPlaces

            override fun keepPhotoPlaces(on: Boolean) {
                (context.applicationContext as LibrePodsApplication).garden.pages.photos.keepPlaces = on
            }

            // Being used from another device: the helper does it where it runs; else the
            // accessibility service, explained first in full before Android's settings.
            override fun controlTurningOn(then: (Boolean) -> Unit) {
                if (dev.opengarden.app.live.PhoneControl.ready || dev.opengarden.helper.HelperLink.of(context).running) then(true)
                else dev.opengarden.app.live.ControlDisclosure.ask(context, then)
            }

            @Composable
            override fun controlNeeds(): String? {
                val service by me.kavishdevar.librepods.services.LibrePodsAccessibilityService.instance.collectAsState()
                val helper by dev.opengarden.helper.HelperLink.of(context).state.collectAsState()
                return if (service == null && helper !is dev.opengarden.helper.HelperState.Running) "Needs Android’s accessibility setting for OpenGarden" else null
            }

            // Without the helper, the screen is shown only when started here (Android asks each time).
            // Apps on a computer's own screen take the helper (the full build only).
            override val opensAppsApart: Boolean get() = dev.opengarden.helper.HelperLaunch.AVAILABLE

            override val showScreen: (() -> Unit)? = if (dev.opengarden.helper.HelperLink.of(context).isSetUp()) null else {
                { context.startActivity(dev.opengarden.app.live.ShowPhoneActivity.intent(context)) }
            }

            // The camera window needs the helper: where it was never set up, there is no row for it.
            override val cameraWindow: (() -> Unit)? = if (dev.opengarden.helper.HelperLink.of(context).isSetUp()) {
                { context.startActivity(Intent(context, dev.opengarden.app.camera.CameraWindowActivity::class.java)) }
            } else {
                null
            }

            override fun image(bytes: ByteArray): ImageBitmap? = runCatching {
                // From another device: its size first, and only one that fits is decoded (security #22).
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (!dev.opengarden.core.pages.PictureLimits.fits(bounds.outWidth, bounds.outHeight)) return@runCatching null
                // Never more than a screen needs.
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 4096) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
            }.getOrNull()

            override fun open(file: File) = openHere(context, file)

            override val canPick = true

            override fun pick(then: (List<File>) -> Unit) {
                asking[0] = then
                runCatching { picker.launch(arrayOf("*/*")) }.onFailure { asking[0] = null }
            }
        }
    }
}

/**
 * Opens [file] with the app that would open it on this phone. Files only the app can reach
 * (where the device pages keep their copies) are copied where other apps may be handed them.
 */
internal fun openHere(context: Context, file: File) {
    val handed = if (servable(context, file)) file else {
        File(context.cacheDir, "open").apply { mkdirs() }.let { folder ->
            File(folder, file.name).also { copy -> file.copyTo(copy, overwrite = true) }
        }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", handed)
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, Receiving.mimeOf(file.name) ?: "*/*")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(view)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app on this phone opens ${file.name}.", Toast.LENGTH_LONG).show()
    }
}

/** Inside one of the folders the app's FileProvider hands out (res/xml/file_paths.xml). */
private fun servable(context: Context, file: File): Boolean {
    val path = runCatching { file.canonicalPath }.getOrNull() ?: return false
    return listOf(context.cacheDir, Environment.getExternalStorageDirectory()).any { root ->
        path.startsWith(root.canonicalPath + File.separator)
    }
}
