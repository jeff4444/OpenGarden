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

import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Root
import dev.opengarden.ui.SharedFolders
import java.io.InputStream

/**
 * How the Files page reaches the phone's files, which is all that differs between the two
 * builds ([filesAccess]): the full build reads shared storage through the file system, under All
 * files access (AllFiles, src/full); the Play build only the folders the person picked, through
 * Android's own folder picker (PickedFolders, src/play). [PhoneFiles] does the rest the same way
 * for both: asking, paging and sorting, and where a file sent to the phone goes.
 *
 * Paths are whatever the access makes them; other devices only ever hand them back. Each one
 * checks a path it is given lies inside one of its roots before reading or writing anything.
 */
internal interface FilesAccess {
    /** Null when files can be shared now; else the words for what is missing ("Files need All files access on Pixel 6a"). */
    fun missing(): String?

    fun roots(): List<Root>

    /** What is in the folder at [path], hidden things left out, in no order. NOT_FOUND if it isn't a folder there. */
    fun children(path: String): List<Item>

    /** Changes whenever the folder at [path] gains, loses or renames something; null if that can't be told. */
    fun stamp(path: String): Long?

    /** The page's entries for [items], from one listing of [children]: sizes, dates, and how many things a folder holds. */
    fun entries(items: List<Item>): List<FileEntry>

    fun stat(path: String): FileEntry

    fun search(query: String, cursor: String?, limit: Int): Page<FileEntry>

    /** A JPEG of the picture or video at [path], no wider or taller than [size]; null for anything else. */
    fun thumbnail(path: String, size: Int): ByteArray?

    /** The file's bytes from [offset] on. */
    fun open(path: String, offset: Long): InputStream

    /** Somewhere to write a file sent into the folder at [folder]. */
    fun intoFolder(folder: String, name: String, size: Long, mime: String?): Incoming

    /**
     * Asks the person on this phone for what is [missing], when another device's page presses
     * "Ask". False where the usual asking notification ([PhoneAsker]) does it.
     */
    fun ask(): Boolean = false

    /** The folders the person chose, for the list on the phone's own page; null where there is no choosing. */
    val folders: SharedFolders? get() = null
}

/** A file or folder as a listing found it, before the page's entry for it is made. An access may keep more on it. */
internal open class Item(val path: String, val name: String, val folder: Boolean, val size: Long, val modified: Long)
