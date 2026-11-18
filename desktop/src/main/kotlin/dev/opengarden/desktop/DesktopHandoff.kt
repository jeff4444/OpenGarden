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

import dev.opengarden.core.Beacon
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Handoff
import dev.opengarden.core.HandoffChannel
import dev.opengarden.core.HandoffEngine
import dev.opengarden.core.HandoffLog
import dev.opengarden.core.Member
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.UUID

/**
 * Hand-off on this computer: the native layer sees and does, the core's [HandoffEngine] decides,
 * and what the engine says about the earbuds goes out over the garden's links and as a beacon.
 *
 * [describe]: the native layer is told which AirPods the garden knows, and the keys that tell
 * their broadcasts from anyone else's. A Mac's own Bluetooth knows AirPods it is paired with by
 * itself; Windows doesn't, so the Windows app says.
 */
class DesktopHandoff(
    private val native: Native,
    private val member: Member,
    private val settings: Settings,
    kind: DeviceKind,
    private val describe: Boolean = false,
    /** Where what hand-off did, and why, is kept (the garden's folder, "handoff.log"). */
    private val log: HandoffLog? = null,
) {

    /** What the garden window shows about the AirPods this computer knows. */
    data class Status(val name: String, val address: String, val here: Boolean, val playing: Boolean, val nearby: Boolean, val holder: String?, val holderPlaying: Boolean, val note: String)

    @Volatile var status: Status? = null
        private set

    /** Called (on the native layer's thread) when [status] changes. */
    @Volatile var onChange: () -> Unit = {}

    private var earbuds: String? = null
    private var listeningFor: Map<UUID, Pair<String, Beacon.State>> = emptyMap()
    private var knownMembers: Set<String> = emptySet()
    private var knownKey = ""

    private val hands: HandoffEngine.Hands = object : HandoffEngine.Hands {
        override fun take() { native.tell("earbuds.take") }
        override fun release() { native.tell("earbuds.release") }
        override fun pause() { native.tell("media.pause") }
        override fun quiet(on: Boolean) { native.tell("speakers.quiet") { put("on", on) } }
        override fun say(state: Beacon.State?) {
            val earbuds = earbuds ?: return
            channel.say(earbuds, state, engine.ownTag)
            native.tell("beacon.say") { state?.let { member.beacon(earbuds, it) }?.let { put("uuid", it.toString()) } }
        }
        override fun note(text: String) {
            println("hand-off: $text")
            log?.write(text)
        }
    }

    val engine: HandoffEngine = HandoffEngine(kind, hands, wanted())

    /** What the native layer was last told of the garden's AirPods. */
    private var described: List<Triple<String, String?, String?>>? = null

    private val channel: HandoffChannel = HandoffChannel(member) { from, kind, about, state, tag ->
        if (about == earbuds) engine.heard(from, kind, state, System.currentTimeMillis(), tag)
    }

    init {
        member.add(channel)
        native.on("earbuds.seen", ::seen)
        native.on("earbuds.took") { took ->
            // Which stage of the take failed (or how long it took), for the hand-off log.
            val why = took["why"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val seconds = took["seconds"]?.jsonPrimitive?.doubleOrNull
            val detail = listOfNotNull(why, seconds?.let { "%.1f s".format(java.util.Locale.ROOT, it) }).joinToString(", ").ifEmpty { null }
            engine.takeEnded(took["ok"]?.jsonPrimitive?.boolean == true, detail)
        }
        native.on("beacon.heard") { message ->
            val uuid = runCatching { UUID.fromString(message["uuid"]!!.jsonPrimitive.content) }.getOrNull() ?: return@on
            val (device, state) = listeningFor[uuid] ?: return@on
            val kind = member.state.devices.firstOrNull { it.id == device }?.kind ?: DeviceKind.PHONE
            engine.heard(device, kind, state, System.currentTimeMillis())
        }
        native.ask("earbuds.watch") { if (describe) airPods(this) }
    }

    /**
     * The garden's AirPods for the native layer: their addresses, their identity keys and their
     * status keys where a phone gave them. The status key reads who the AirPods say has them, which
     * is how a PC knows a take really brought them over (Windows keeps their output up for a while
     * after they've gone).
     */
    private fun airPods(into: kotlinx.serialization.json.JsonObjectBuilder) {
        val known = gardenAirPods()
        described = known
        into.putJsonArray("addresses") { known.forEach { add(it.first) } }
        into.putJsonArray("keys") { known.mapNotNull { it.second }.forEach { add(it) } }
        into.putJsonArray("encs") { known.mapNotNull { it.third }.forEach { add(it) } }
        into.put("self", ProcessHandle.current().pid())
    }

    private fun gardenAirPods(): List<Triple<String, String?, String?>> = member.state.devices
        .filter { it.kind == DeviceKind.EARBUDS && (it.model.startsWith("AirPods") || it.name.contains("AirPods") || "irk" in it.details) }
        .map { Triple(it.id, it.details["irk"], it.details["enc"]) }
        .sortedBy { it.first }

    /** The person's choices changed. */
    fun settingsChanged() {
        engine.settings = wanted()
    }

    fun bringHere() = engine.takeNow(System.currentTimeMillis())
    fun letGo() = engine.releaseNow(System.currentTimeMillis())

    private fun wanted() = Handoff.Settings(switchOnPlay = settings.handoff, takeFromBusy = settings.takeFromBusy, follow = settings.follow)

    /** Ten times a second: what the native layer sees of the AirPods and of this computer. */
    private fun seen(message: JsonObject) {
        fun flag(name: String) = message[name]?.jsonPrimitive?.boolean == true
        val garden = member.state
        // The garden learnt of AirPods, or of their key: the native layer should know them too.
        if (describe && gardenAirPods() != described) native.tell("earbuds.watch") { airPods(this) }
        if (garden.inGarden != true || !flag("found")) {
            if (status != null) {
                status = null
                onChange()
            }
            return
        }
        val address = message["address"]!!.jsonPrimitive.content
        val name = message["name"]!!.jsonPrimitive.content
        val members = garden.devices.filter { it.kind != DeviceKind.EARBUDS }.map { it.id }.toSet()
        // A new garden key, or the next five minutes, makes new beacons: say this computer's again,
        // and listen for the others' new ones.
        val rekeyed = garden.keyId + "/" + Beacon.window() != knownKey
        if (address != earbuds || members != knownMembers || rekeyed) {
            earbuds = address
            knownMembers = members
            knownKey = garden.keyId + "/" + Beacon.window()
            if (rekeyed) engine.sayAgain()
            // The garden should know these earbuds, and this computer should know every other member's beacons for them.
            member.earbuds(listOf(Member.Earbuds(address, name, model = "")))
            listeningFor = member.beacons(address)
            native.tell("beacon.listen") { putJsonArray("uuids") { listeningFor.keys.forEach { add(it.toString()) } } }
        }
        val now = System.currentTimeMillis()
        val heardAgo = message["heardAgo"]?.jsonPrimitive?.int?.takeIf { it >= 0 }?.toLong()
        val here = flag("here")
        val playing = flag("playing")
        engine.tick(
            HandoffEngine.Seen(
                here = here,
                heardEarbudsAgo = heardAgo,
                worn = flag("worn"),
                hostState = message["state"]?.jsonPrimitive?.int ?: 0,
                playing = playing,
                sinceTouched = message["sinceInput"]?.jsonPrimitive?.int?.toLong() ?: Long.MAX_VALUE / 4,
                // A native layer that can't tell media from a chime doesn't say: its sounds wait.
                media = flag("media"),
                // Who the AirPods say has them (the end of that device's Bluetooth address).
                holder = message["holder"]?.jsonPrimitive?.content?.lowercase()?.takeIf { it.length == 6 },
            ),
            now,
        )
        val holder = engine.holding(now)
        val next = Status(
            name = name,
            address = address,
            here = here,
            playing = playing,
            nearby = heardAgo != null && heardAgo <= HandoffEngine.EARBUDS_HEARD_FOR,
            holder = holder?.first,
            holderPlaying = holder?.second == Beacon.State.BUSY,
            note = engine.last,
        )
        if (next != status) {
            status = next
            onChange()
        }
    }
}
