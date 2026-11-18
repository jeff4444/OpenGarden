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

package dev.opengarden.core.activity

import dev.opengarden.core.Member
import java.io.Closeable

/**
 * Puts what happens to the garden itself into [activities]: every device that joins, with Remove
 * (the defence when a member is taken over and lets in a device of its own, see
 * [dev.opengarden.core.AdmissionProof]), and every device this one turns away.
 */
fun Activities.follow(member: Member): Closeable = member.listen(object : Member.Notices {
    override fun joined(device: String, name: String, by: String, byName: String?, how: String) =
        this@follow.joined(device, name, byName, how) { member.remove(device) }

    override fun left(device: String) = this@follow.left(device)

    override fun turnedAway(device: String, name: String, why: String) = this@follow.turnedAway(device, name, why)

    override fun followed(by: String, byName: String?, others: List<String>) = this@follow.merged(by, byName, others)
})
