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

/**
 * The paths the Play build's Files shows other devices, worked out without Android so they can
 * be tested. "/Camera/2026/IMG_1.jpg" is the picked folder named Camera, then 2026 inside it,
 * then IMG_1.jpg: each step is a name as the folder's provider gives it. A picked folder is a
 * root of its own ("/Camera"), as Download and DCIM are in the full build, so a Mac or PC on any
 * version shows them the same way. The other devices never look inside a path; they only hand
 * it back.
 */
internal object FolderPaths {
    /** The provider of the phone's own storage and its SD cards, whose document ids are paths. */
    const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    /** What a slash in a name becomes, so a name is always one step ("/" is allowed in some cloud providers' names). */
    private const val SLASH = '∕'

    /** [name] as one step of a path. */
    fun step(name: String): String = name.replace('/', SLASH)

    /** Whether something named [name] is listed: nothing hidden, nothing that isn't a name. */
    fun shown(name: String): Boolean = name.isNotEmpty() && !name.startsWith(".")

    /** The path of the picked folder named [name]. */
    fun root(name: String): String = "/$name"

    /** The path of [name] inside the folder at [path]. */
    fun child(path: String, name: String): String = "$path/${step(name)}"

    /**
     * The picked folder's name and the steps inside it; null if [path] isn't one of these paths,
     * or goes through something hidden, "." or "..".
     */
    fun split(path: String): Pair<String, List<String>>? {
        if (!path.startsWith("/") || '\u0000' in path) return null
        val steps = path.substring(1).split('/')
        if (steps.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (steps.drop(1).any { !shown(it) }) return null
        return steps.first() to steps.drop(1)
    }

    /** The name a newly picked folder goes by: its own, made one step that isn't hidden. */
    fun rootName(name: String?): String = step(name.orEmpty()).trim().trimStart('.').trim().ifEmpty { "Folder" }

    /** [name], else "name (2)", "name (3)"…: no two picked folders go by the same name. */
    fun unique(name: String, taken: Collection<String>): String =
        if (name !in taken) name else generateSequence(2) { it + 1 }.map { "$name ($it)" }.first { it !in taken }

    /**
     * The document id of what [steps] lead to inside the folder whose id is [rootId], where the
     * provider's ids are paths: the phone's own storage, "primary:Documents" and then
     * "primary:Documents/Scans/May.pdf". Null for any other provider, whose ids are its own and
     * say nothing of where a document is; there, each step is looked up by name.
     */
    fun guessId(authority: String?, rootId: String, steps: List<String>): String? {
        if (authority != EXTERNAL_STORAGE || ':' !in rootId) return null
        if (steps.isEmpty()) return rootId
        // A name that had a slash in it can't be on the phone's own storage: don't guess.
        if (steps.any { SLASH in it }) return null
        val inside = steps.joinToString("/")
        return if (rootId.endsWith(":") || rootId.endsWith("/")) rootId + inside else "$rootId/$inside"
    }

    /** The last name in a document id that is a path ("primary:Documents/Scans" → "Scans"), for a folder whose provider gives no name. */
    fun lastName(documentId: String): String = documentId.substringAfter(':').trimEnd('/').substringAfterLast('/')
}
