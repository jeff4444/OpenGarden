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

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member

/** Turns what a [Member] knows into the rows the screens show, the same way on the phone and the computers. */
object Lines {

    /** The garden's phones and computers: this device first, then by name. */
    fun members(state: Member.State): List<DeviceRecord> =
        state.devices.filter { it.kind != DeviceKind.EARBUDS }.sortedWith(compareBy({ it.id != state.selfId }, { it.name.lowercase() }))

    /** The members this device can't reach right now, by name. */
    fun away(state: Member.State): List<String> = members(state).filter { it.id != state.selfId && it.id !in state.linked }.map { it.name }

    /** Why the one member this device can't reach isn't connected; null if it is more than one, or nothing is known. */
    fun awayWhy(state: Member.State): String? =
        members(state).filter { it.id != state.selfId && it.id !in state.linked }.singleOrNull()?.let { Wording.reason(state.health[it.id]) }

    /** [toDo] is something still to be set up on this device, said on its own row ("Clipboard not set up"). */
    fun member(record: DeviceRecord, state: Member.State, toDo: String? = null): DeviceLine = when {
        record.id == state.selfId -> DeviceLine(record.id, PictureOf(record), record.name, detail = listOfNotNull(Wording.device(record.kind).replaceFirstChar { it.uppercase() }, toDo).joinToString(" · "))
        record.id in state.linked -> DeviceLine(record.id, PictureOf(record), record.name, live = "Connected · Wi-Fi")
        else -> DeviceLine(
            record.id, PictureOf(record), record.name,
            detail = listOfNotNull(Wording.lastHere(state.lastHere[record.id]), Wording.reasonLine(state.health[record.id])).joinToString(" · "),
        )
    }

    /** Earbuds this device isn't paired with itself: all it knows is who is. */
    fun earbudsElsewhere(record: DeviceRecord, state: Member.State): DeviceLine =
        DeviceLine(record.id, PictureOf(record), record.name, detail = "Paired with ${state.devices.firstOrNull { it.id == record.updatedBy }?.name ?: "another device"}")

    /** A member's page. [own] pages can be left; others can be removed. */
    fun memberPage(record: DeviceRecord, state: Member.State): DevicePageView {
        val line = member(record, state)
        return DevicePageView(
            kind = Wording.kind(record.kind),
            picture = line.picture,
            name = line.name,
            live = if (record.id in state.linked) "Connected over Wi-Fi" else null,
            detail = line.detail,
            facts = listOfNotNull(record.system.takeIf { it.isNotEmpty() }, Wording.joined(record)),
            remove = if (record.id == state.selfId) "Leave your garden" else "Remove from your garden",
            page = pageDevice(record, state),
        )
    }
}
