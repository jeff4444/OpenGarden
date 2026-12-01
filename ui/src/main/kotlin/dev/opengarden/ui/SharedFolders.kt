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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * The folders a device lets its others see in Files, where it shares only folders the person
 * chose (a phone from Google Play, which can't have All files access) rather than all of its
 * storage. Its own page lists them under Files.
 */
interface SharedFolders {
    /** Their names, as the other devices see them. Compose state, so the list follows. */
    val names: List<String>

    /** Opens the system's folder picker; the folder chosen there joins the list. */
    fun add()

    fun remove(name: String)
}

/** Null where Files shows all that is shared, with no folders to choose. */
val LocalSharedFolders = staticCompositionLocalOf<SharedFolders?> { null }

/**
 * Under the Files switch: "Folders your devices can see", each with a way to stop sharing it,
 * and Add folder. Nothing where the device has no folders to choose ([LocalSharedFolders]).
 */
@Composable
internal fun ColumnScope.SharedFolderRows() {
    val folders = LocalSharedFolders.current ?: return
    val names = folders.names
    Hairline(inset = 46.dp)
    Column(
        Modifier.fillMaxWidth().padding(start = 46.dp, end = 14.dp, top = 12.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say(SharedFolderWords.TITLE, look.type.bodyStrong)
            Say(SharedFolderWords.WHAT, look.type.small, color = look.colors.quiet)
        }
        if (names.isEmpty()) Say(SharedFolderWords.NONE, look.type.small, color = look.colors.quiet)
        for (name in names) {
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Folder, look.colors.quiet, 18.dp)
                Say(name, look.type.note, Modifier.weight(1f), lines = 1)
                RoundIcon(Icons.Close, SharedFolderWords.remove(name), { folders.remove(name) }, size = 32.dp, color = look.colors.well)
            }
        }
        SmallButton(SharedFolderWords.ADD, folders::add, icon = Icons.Plus, strong = names.isEmpty())
        Say(SharedFolderWords.LIMITS, look.type.tiny, color = look.colors.quiet)
    }
}

/** The words of the folder list, in one place. */
internal object SharedFolderWords {
    const val TITLE = "Folders your devices can see"
    const val WHAT = "Your other devices can look through these, copy files from them and add files to them."
    const val NONE = "None yet: your other devices see no folders here."
    const val ADD = "Add folder"
    const val LIMITS = "Android doesn’t let apps have all of storage or the Download folder itself. Folders inside them are fine."

    fun remove(name: String) = "Stop sharing $name"
}
