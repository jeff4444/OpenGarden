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

import dev.opengarden.core.Clipboard
import dev.opengarden.core.ClipboardSync
import dev.opengarden.core.Member
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.util.concurrent.Executors

/**
 * This computer's part in the shared clipboard: the native layer watches and writes the clipboard
 * (the pasteboard, on a Mac), the core's [ClipboardSync] decides everything else. This only passes
 * between the two.
 */
class DesktopClipboard(private val native: Native, member: Member, folder: File) : ClipboardSync.Local {
    override val clips = File(folder, "clips")
    val sync = ClipboardSync(member, this)

    // Taking a copy in means reading all of it once; not on the thread the native layer reports on.
    private val work = Executors.newSingleThreadExecutor { Thread(it, "clipboard").apply { isDaemon = true } }

    init {
        member.add(sync)
        native.on("pasteboard.copied") { message ->
            work.execute {
                runCatching {
                    val found = message["items"]!!.jsonArray.map { it.jsonObject }
                    val items = found.map {
                        Clipboard.Item(Clipboard.Kind.valueOf(it["kind"]!!.jsonPrimitive.content), it["mime"]!!.jsonPrimitive.content, it["name"]!!.jsonPrimitive.content)
                    }
                    sync.copied(items, found.map { File(it["path"]!!.jsonPrimitive.content) }, message["sensitive"]?.jsonPrimitive?.boolean ?: false)
                }
            }
        }
        native.ask("pasteboard.watch") {
            put("folder", File(clips, "out").absolutePath)
            // Files pasted from another device must still be there after the app restarts.
            put("inbox", File(folder, "inbox").absolutePath)
            put("max", Clipboard.MAX_BYTES)
        }
    }

    override fun write(clip: Clipboard.Clip, files: List<File>): Boolean {
        // Copied on another device: marked as downloaded, so a copy pasted anywhere keeps the mark (security #12).
        for (file in files) dev.opengarden.core.pages.Downloaded.mark(file.toPath())
        return native.ask("pasteboard.write", seconds = 30) {
            put("sensitive", clip.sensitive)
            putJsonArray("items") {
                clip.items.forEachIndexed { index, item ->
                    addJsonObject {
                        put("kind", item.kind.name)
                        put("mime", item.mime)
                        put("name", item.name)
                        put("path", files[index].absolutePath)
                    }
                }
            }
        } != null
    }
}
