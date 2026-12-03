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

package dev.opengarden.core.live

import dev.opengarden.core.Crypto
import dev.opengarden.core.Member
import dev.opengarden.core.pages.Wire
import dev.opengarden.core.toBase64Url
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Live sessions on the garden's links, channel [CHANNEL]: tells every member what this device can
 * send and show ([Offer]), asks a device for a session and grants one, and ends them. The picture
 * and sound never come here: they go over each session's own [LiveChannel], which [host] opens.
 *
 * A device with no [host] (an app built without live sessions) still says it sends and shows
 * nothing, so others know not to ask. The messages are in docs/PROTOCOL.md, "Live sessions".
 *
 * ```
 * val live = LiveService(member, host, File(folder, "live"))
 * member.add(live)
 * ```
 *
 * Everything that changes its state happens on one thread of its own, in order; the host is
 * called on another, so a host starting its encoder holds up neither the link nor the screens;
 * listeners hear on a third. [folder] keeps this device's switches.
 */
class LiveService(
    private val member: Member,
    private val host: LiveHost?,
    private val folder: File,
) : Member.Feature, Live, Closeable {

    override val channel: Int get() = CHANNEL

    private val turn = ScheduledThreadPoolExecutor(1) { Thread(it, "live").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    private val hostTurn = Executors.newSingleThreadExecutor { Thread(it, "live-host").apply { isDaemon = true } }
    private val telling = Executors.newSingleThreadExecutor { Thread(it, "live-tell").apply { isDaemon = true } }

    private val listeners = CopyOnWriteArrayList<LiveListener>()
    private val switches = Switches(folder)

    /** What each device last said it sends and shows; kept while it is away. */
    private val offers = ConcurrentHashMap<String, Offer>()

    /** Who this device is linked to, as this feature has heard. */
    private val here: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // The rest is the turn's alone.
    private val live = LinkedHashMap<String, Session>()
    private val asks = HashMap<Long, Ask>()
    /** Links whose first OFFER this device has answered with its own. */
    private val answered = HashSet<String>()
    /** Links its own OFFER couldn't go over yet (an older app's link, replaced since by one it can). */
    private val unheard = HashSet<String>()
    private val differs = HashMap<String, Int>()
    private var lastSaid: Offer? = null

    @Volatile private var snapshot: List<Session> = emptyList()
    @Volatile private var closed = false
    private val nextAsk = AtomicLong(1)

    /** How long an asked device has to answer. For tests. */
    internal var answerMs = ANSWER_MS

    /** How long the person here is given to answer an ask; [ASKED_MS] but under test. */
    internal var askedMs = ASKED_MS

    /** How often a device may open a link here, or a window by inviting this one (security #23). For tests. */
    internal var openEveryMs = OPEN_EVERY_MS
    internal var inviteEveryMs = INVITE_EVERY_MS

    private sealed class Ask(val device: String) {
        var timeout: ScheduledFuture<*>? = null
        abstract fun fail(error: LiveError)
    }

    private class Starting(device: String, val request: Request, val output: Output, val future: CompletableFuture<String>) : Ask(device) {
        override fun fail(error: LiveError) {
            future.completeExceptionally(error)
        }
    }

    private class Opening(device: String, val future: CompletableFuture<Unit>) : Ask(device) {
        override fun fail(error: LiveError) {
            future.completeExceptionally(error)
        }
    }

    @Serializable private data class Asking(val id: Long, val request: Request)
    @Serializable private data class Granting(val id: Long, val grant: Grant)
    @Serializable private data class Refusing(val id: Long, val code: String, val words: String)
    @Serializable private data class Stopping(val session: String, val why: String? = null)
    @Serializable private data class Opener(val id: Long, val url: String, val at: Double? = null)
    @Serializable private data class Done(val id: Long)
    @Serializable private data class Inviting(val id: Long, val request: Request)
    @Serializable private data class Allowing(val kind: Kind)
    @Serializable private data class Holding(val id: Long, val ms: Long)

    /** A request the person here is being asked about ([Question]), and what to do on a yes. */
    private class Pending(val question: Question, val id: Long, val then: () -> Unit) {
        var timeout: ScheduledFuture<*>? = null
    }

    /** The questions waiting for the person here, by id. The turn's alone. */
    private val pending = LinkedHashMap<String, Pending>()
    @Volatile private var questionsNow: List<Question> = emptyList()
    /** What this device invited each device to watch, and when: the request that comes back isn't asked about. */
    private val invitations = HashMap<Pair<String, Kind>, Pair<Long, Boolean>>()
    /** When the person here last said no to each device: it isn't asked again for a moment. */
    private val saidNo = HashMap<String, Long>()

    init {
        folder.mkdirs()
        host?.attach(this)
        // Features can miss a link coming or going (see DeviceServices.reconcile): what this one
        // believes is checked against the garden's own state now and then.
        turn.scheduleWithFixedDelay({ runCatching { reconcile() } }, RECONCILE_S, RECONCILE_S, TimeUnit.SECONDS)
    }

    // ---- The garden's links ---------------------------------------------------------------------

    override fun linked(member: String) {
        here += member
        later {
            answered -= member
            if (say(member)) unheard -= member else unheard += member
        }
    }

    override fun unlinked(member: String) {
        here -= member
        later { gone(member) }
    }

    override fun received(member: String, body: ByteArray) {
        if (body.isEmpty()) return
        val type = body[0].toInt() and 0xFF
        val text = String(body, 1, body.size - 1, Charsets.UTF_8)
        // Read on this feature's own thread: the link's goes straight back to reading.
        later { route(member, type, text) }
    }

    private fun route(from: String, type: Int, text: String) {
        when (type) {
            OFFER -> heard(from, text)
            REQUEST -> asked(from, text)
            GRANT -> read(text, Granting.serializer())?.let { granted(from, it) }
            REFUSE -> read(text, Refusing.serializer())?.let { refused(from, it) }
            STOP -> read(text, Stopping.serializer())?.let { stopped(from, it) }
            OPEN -> read(text, Opener.serializer())?.let { opening(from, it) }
            DONE -> read(text, Done.serializer())?.let { done(from, it) }
            INVITE -> read(text, Inviting.serializer())?.let { invited(from, it) }
            ALLOW -> read(text, Allowing.serializer())?.let { allowAsked(from, it) }
            WAIT -> read(text, Holding.serializer())?.let { holding(from, it) }
            // A message from a newer version: nothing to do with it.
            else -> Unit
        }
    }

    /** Says this device's offer to [device]; false if the link can't carry it (yet). */
    private fun say(device: String): Boolean = send(device, OFFER, Offer.serializer(), ownOffer())

    private fun heard(from: String, text: String) {
        val offer = readOffer(text) ?: return
        val before = offers.put(from, offer)
        if (before != offer) tell { it.offerChanged(from, offer) }
        // An offer sent as the link came up can arrive before the other end's feature listens,
        // and be lost: so the first one heard on a link is answered once with this device's own.
        if (answered.add(from)) say(from)
    }

    /** The link to [device] went: its sessions end, and whatever was asked of it fails. */
    private fun gone(device: String) {
        answered -= device
        unheard -= device
        differs -= device
        val away = "${name(device)} is away."
        for (session in live.values.filter { it.peer == device }) finish(session, away, peer = false, host = true)
        for ((id, ask) in asks.entries.filter { it.value.device == device }) {
            asks.remove(id)
            ask.timeout?.cancel(false)
            fail(ask, LiveError(LiveError.Code.AWAY, away))
        }
        // A question for a device that has gone answers itself.
        val unasked = pending.values.filter { it.question.device == device }
        for (waiting in unasked) {
            pending.remove(waiting.question.id)
            waiting.timeout?.cancel(false)
        }
        if (unasked.isNotEmpty()) questionsPublished()
    }

    // ---- Sending: a device asks this one ----------------------------------------------------------

    private fun asked(from: String, text: String) {
        val message = runCatching { Wire.json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val id = (message["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return
        // A kind or a codec from a newer version is something this device doesn't send.
        val asked = runCatching { Live17.json.decodeFromJsonElement(Asking.serializer(), message).request }.getOrNull()
            ?: return refuse(from, id, LiveError(LiveError.Code.NOT_OFFERED, "$selfName can't send that."))
        problem(asked)?.let { return refuse(from, id, it) }
        if (host == null) return
        // Used, not only watched, only where this device can be used now (a phone's helper or its
        // accessibility service, a Mac's Accessibility): else it is watched, and asked about as such.
        val usable = runCatching { ownOffer().control }.getOrDefault(false)
        // What the person here chose to show, by inviting [from] to it a moment ago, is theirs to have.
        val invited = invitations[from to asked.kind]?.takeIf { System.currentTimeMillis() - it.first < INVITED_MS && (!asked.control || it.second) } != null
        if (invited) return begin(from, id, if (asked.control && !usable) asked.copy(control = false) else asked)
        // And only where the person here switched that on.
        val request = if (asked.control && !(switches.control && usable)) asked.copy(control = false) else asked
        consent(from, id, request) { begin(from, id, request) }
    }

    /**
     * Asks the person here whether [from] may have [request], unless there is no need: the kind
     * shows nothing of this device, or the person allowed [from] before and asked to be asked only
     * once. On a yes, [then]; on a no, or none in [askedMs], [from] is refused, in words that tell
     * the two apart. [from] is told to wait meanwhile.
     */
    private fun consent(from: String, id: Long, request: Request, then: () -> Unit) {
        if (request.kind !in ASKED) return then()
        val now = System.currentTimeMillis()
        if (!switches.askEvery && switches.allows(from, request.control)) return then()
        // One question at a time from a device, and none for a moment after a no.
        if (pending.values.any { it.question.device == from } || (saidNo[from]?.let { now - it < QUIET_AFTER_NO_MS } == true)) {
            return refuse(from, id, LiveError(LiveError.Code.BUSY, "$selfName is already asking, or said no a moment ago."))
        }
        val question = Question(Crypto.randomBytes(9).toBase64Url(), from, name(from), request.kind, request.control, remember = !switches.askEvery, since = now)
        val waiting = Pending(question, id, then)
        pending[question.id] = waiting
        waiting.timeout = turn.schedule({ answered(question.id, false, unanswered = true) }, askedMs, TimeUnit.MILLISECONDS)
        send(from, WAIT, Holding.serializer(), Holding(id, askedMs))
        questionsPublished()
    }

    /** [allow] is the person's answer to [question]; [unanswered] when nobody gave one in time. */
    private fun answered(question: String, allow: Boolean, unanswered: Boolean = false) {
        val waiting = pending.remove(question) ?: return
        waiting.timeout?.cancel(false)
        questionsPublished()
        val asked = waiting.question
        // Nobody there in time isn't a no: the ask has gone, so a new one may come at once.
        if (unanswered) {
            return refuse(asked.device, waiting.id, LiveError(LiveError.Code.NOT_OFFERED, "$selfName didn't answer in time. Start again and allow it there."))
        }
        if (!allow) {
            saidNo[asked.device] = System.currentTimeMillis()
            return refuse(asked.device, waiting.id, LiveError(LiveError.Code.NOT_OFFERED, "$selfName didn't allow it."))
        }
        if (asked.remember) switches.allow(asked.device, asked.control)
        if (isLinked(asked.device)) waiting.then()
    }

    private fun questionsPublished() {
        val now = pending.values.map { it.question }
        questionsNow = now
        tell { it.questionsChanged(now) }
    }

    /** When each thing that puts something in front of the person here last happened, by who and what. */
    private val lastAt = HashMap<Pair<String, String>, Long>()

    /** Whether [what] may happen now: not within [everyMs] of the last time. Notes it if so. */
    private fun seldom(what: Pair<String, String>, everyMs: Long): Boolean {
        val now = System.currentTimeMillis()
        val last = lastAt[what]
        if (last != null && now - last < everyMs) return false
        lastAt[what] = now
        return true
    }

    /** The source is asking its person: the ask is given that long, and a little more, to be answered. */
    private fun holding(from: String, message: Holding) {
        val ask = asks[message.id] ?: return
        if (ask.device != from) return
        ask.timeout?.cancel(false)
        val id = message.id
        ask.timeout = turn.schedule({
            if (asks.remove(id) === ask) fail(ask, LiveError(LiveError.Code.FAILED, "Nobody answered on ${name(from)}."))
        }, message.ms.coerceIn(0, ASKED_MS) + answerMs, TimeUnit.MILLISECONDS)
    }

    /** Starts sending [request] to [from], who asked for it as [id]: everything is allowed by now. */
    private fun begin(from: String, id: Long, request: Request) {
        problem(request)?.let { return refuse(from, id, it) }
        val host = host ?: return
        val session = Crypto.randomBytes(16).toBase64Url()
        val key = Crypto.randomBytes(32)
        hostTurn.execute {
            val sending = try {
                host.send(session, key.copyOf(), request, from)
            } catch (e: LiveError) {
                later { refuse(from, id, e) }
                return@execute
            } catch (e: Exception) {
                later { refuse(from, id, LiveError(LiveError.Code.FAILED, "$selfName couldn't send ${thing(request.kind)}.", e)) }
                return@execute
            }
            later {
                // The link, or the switch, may have gone while the host was starting.
                if (!isLinked(from) || problem(request) != null) {
                    key.fill(0)
                    endHost(session, null)
                    problem(request)?.let { refuse(from, id, it) }
                    return@later
                }
                val grant = Grant(session, hosts(from), sending.port, key.toBase64Url(), sending.video, sending.audio, control = request.control)
                // The host's listener holds its own copy until the watcher is in; this one is done.
                key.fill(0)
                val started = Session(session, from, request.kind, sending = true, request = request, since = System.currentTimeMillis())
                live[session] = started
                published()
                if (!send(from, GRANT, Granting.serializer(), Granting(id, grant))) finish(started, null, peer = false, host = true)
            }
        }
    }

    /** Why this device won't send [request] now, or null if it will. */
    private fun problem(request: Request): LiveError? {
        val kind = request.kind
        if (host == null) return LiveError(LiveError.Code.NOT_OFFERED, "$selfName can't send ${thing(kind)}.")
        if (!sharing(kind)) return LiveError(LiveError.Code.NOT_OFFERED, switchedOff(kind))
        val offer = ownOffer()
        if (kind !in offer.sends) {
            val needs = offer.needs[kind] ?: return LiveError(LiveError.Code.NOT_OFFERED, "$selfName can't send ${thing(kind)}.")
            return LiveError(LiveError.Code.NEEDS_PERMISSION, needs)
        }
        if (kind == Kind.SCREEN && request.display == Request.NEW_DISPLAY && !offer.separate) {
            return LiveError(LiveError.Code.NOT_OFFERED, if (separateAllowed) "$selfName can't make a separate screen." else "Separate screens are switched off on $selfName.")
        }
        return runCatching { host?.refuses(request) }.getOrNull()
    }

    /**
     * Where the watcher connects: this device's address on the network its link to [watcher] runs
     * on, which the watcher can surely reach, then its other addresses in case that one won't do.
     */
    private fun hosts(watcher: String): List<String> = (listOfNotNull(member.localAddress(watcher)) + member.addresses()).distinct()

    private fun refuse(to: String, id: Long, error: LiveError) {
        send(to, REFUSE, Refusing.serializer(), Refusing(id, error.code.name, error.words))
    }

    // ---- Watching: this device asks another ------------------------------------------------------

    override fun start(device: String, request: Request, output: Output): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        problemAsking(device)?.let {
            future.completeExceptionally(it)
            return future
        }
        if (host == null) {
            future.completeExceptionally(LiveError(LiveError.Code.NOT_OFFERED, "$selfName can't show ${noun(request.kind, article = true)} from another device."))
            return future
        }
        // Only codecs this device can play: the source takes the first it can make, and a request
        // started elsewhere (an invitation) carries the inviter's own list.
        val fitted = fitted(request)
        ask(Starting(device, fitted, output, future)) { id -> encode(REQUEST, Asking.serializer(), Asking(id, fitted)) }
        return future
    }

    /**
     * [request] with its codec lists cut to what this device decodes, in the same order. A list
     * none of whose codecs it decodes is left as it was: the source then says what it can't do.
     */
    private fun fitted(request: Request): Request {
        val decodes = runCatching { ownOffer().decodes }.getOrDefault(emptySet())
        if (decodes.isEmpty()) return request
        fun cut(codecs: List<Codec>) = codecs.filter { it in decodes }.ifEmpty { codecs }
        return request.copy(
            video = request.video?.let { it.copy(codecs = cut(it.codecs)) },
            audio = request.audio?.let { it.copy(codecs = cut(it.codecs)) },
        )
    }

    /** Why [device] can't be asked anything now, or null if it can. */
    private fun problemAsking(device: String): LiveError? = when {
        closed -> LiveError(LiveError.Code.FAILED, "OpenGarden is closing.")
        !isLinked(device) -> LiveError(LiveError.Code.AWAY, "${name(device)} is away.")
        // An older app: it would never answer.
        offers[device] == null -> LiveError(LiveError.Code.NOT_OFFERED, "${name(device)} needs a newer OpenGarden for this.")
        else -> null
    }

    /** Sends [ask]'s message, and gives it [answerMs] to be answered. */
    private fun ask(ask: Ask, message: (Long) -> ByteArray) {
        val id = nextAsk.getAndIncrement()
        val sent = later {
            asks[id] = ask
            if (!runCatching { member.send(ask.device, CHANNEL, message(id)) }.getOrDefault(false)) {
                asks.remove(id)
                fail(ask, LiveError(LiveError.Code.AWAY, "${name(ask.device)} is away."))
                return@later
            }
            ask.timeout = turn.schedule({
                if (asks.remove(id) === ask) fail(ask, LiveError(LiveError.Code.FAILED, "${name(ask.device)} didn't answer."))
            }, answerMs, TimeUnit.MILLISECONDS)
        }
        if (!sent) ask.fail(LiveError(LiveError.Code.FAILED, "OpenGarden is closing."))
    }

    /**
     * Fails [ask] off the turn: whatever the caller chained to its future runs there, and must
     * not hold up the links.
     */
    private fun fail(ask: Ask, error: LiveError) = outside { ask.fail(error) }

    private fun outside(block: () -> Unit) {
        runCatching { telling.execute(block) }.onFailure { block() }
    }

    private fun granted(from: String, message: Granting) {
        val ask = asks[message.id] as? Starting
        if (ask == null || ask.device != from) {
            // Granted after this device gave up waiting: the source mustn't wait for a watcher.
            if (ask == null) send(from, STOP, Stopping.serializer(), Stopping(message.grant.session))
            return
        }
        asks.remove(message.id)
        ask.timeout?.cancel(false)
        val grant = message.grant
        // Used, not only watched, only where the source granted it: a window here then neither
        // sends input nor offers it. A source from before Grant.control took it as asked.
        val request = if (ask.request.control && grant.control == false) ask.request.copy(control = false) else ask.request
        val session = Session(grant.session, from, request.kind, sending = false, request = request, since = System.currentTimeMillis(), output = ask.output)
        live[session.id] = session
        published()
        val host = host ?: return
        hostTurn.execute {
            val failure = try {
                host.watch(session.id, grant, from, request, ask.output)
                null
            } catch (e: Exception) {
                e
            }
            later {
                when {
                    failure != null -> {
                        val error = failure as? LiveError ?: LiveError(LiveError.Code.FAILED, "${name(from)}'s ${noun(ask.request.kind)} couldn't be shown here.", failure)
                        finish(session, null, peer = true, host = true)
                        fail(ask, error)
                    }
                    session.id in live -> outside { ask.future.complete(session.id) }
                    // Stopped at the other end while it was starting here.
                    else -> fail(ask, LiveError(LiveError.Code.FAILED, "${name(from)} stopped sending."))
                }
            }
        }
    }

    private fun refused(from: String, message: Refusing) {
        val ask = asks[message.id] ?: return
        if (ask.device != from) return
        asks.remove(message.id)
        ask.timeout?.cancel(false)
        val code = LiveError.Code.entries.firstOrNull { it.name == message.code } ?: LiveError.Code.FAILED
        fail(ask, LiveError(code, message.words))
    }

    // ---- Ending ------------------------------------------------------------------------------------

    override fun stop(session: String) {
        later { live[session]?.let { finish(it, null, peer = true, host = true) } }
    }

    /** A session ended at the host's end (the person closed the window, the encoder stopped). */
    fun ended(session: String, why: String?) {
        later { live[session]?.let { finish(it, why, peer = true, host = false) } }
    }

    private fun stopped(from: String, message: Stopping) {
        val session = live[message.session] ?: return
        if (session.peer != from) return
        finish(session, message.why, peer = false, host = true)
    }

    /** Ends [session] here, telling the other end ([peer]) and the platform ([host]) if they don't know. */
    private fun finish(session: Session, why: String?, peer: Boolean, host: Boolean) {
        if (live.remove(session.id) == null) return
        if (peer) send(session.peer, STOP, Stopping.serializer(), Stopping(session.id, why))
        if (host) endHost(session.id, why)
        tell { it.ended(session.id, why) }
        published()
    }

    private fun endHost(session: String, why: String?) {
        val host = host ?: return
        runCatching { hostTurn.execute { runCatching { host.end(session, why) } } }
    }

    private fun published() {
        val now = live.values.toList()
        snapshot = now
        tell { it.sessionsChanged(now) }
    }

    // ---- Open on another device --------------------------------------------------------------------

    override fun open(device: String, url: String, at: Double?): CompletableFuture<Unit> {
        val future = CompletableFuture<Unit>()
        val problem = problemAsking(device)
            ?: if (!web(url)) LiveError(LiveError.Code.NOT_OFFERED, "Only web links can be opened on ${name(device)}.") else null
        if (problem != null) {
            future.completeExceptionally(problem)
            return future
        }
        ask(Opening(device, future)) { id -> encode(OPEN, Opener.serializer(), Opener(id, url, at)) }
        return future
    }

    private fun opening(from: String, message: Opener) {
        val host = host ?: return refuse(from, message.id, LiveError(LiveError.Code.NOT_OFFERED, "$selfName can't open links."))
        // Never a file, an app's own scheme or a script: only what a browser shows.
        if (!web(message.url)) return refuse(from, message.id, LiveError(LiveError.Code.NOT_OFFERED, "$selfName opens only web links."))
        // Not one link after another (security #23).
        if (!seldom(from to "open", openEveryMs)) return refuse(from, message.id, LiveError(LiveError.Code.BUSY, "$selfName opened a link a moment ago."))
        hostTurn.execute {
            val failure = try {
                host.open(message.url, message.at, from)
                null
            } catch (e: Exception) {
                e
            }
            later {
                if (failure == null) {
                    send(from, DONE, Done.serializer(), Done(message.id))
                    tell { it.opened(from, message.url) }
                } else {
                    refuse(from, message.id, failure as? LiveError ?: LiveError(LiveError.Code.FAILED, "$selfName couldn't open it."))
                }
            }
        }
    }

    // ---- Inviting another device to watch -----------------------------------------------------------

    override fun askToAllow(device: String, kind: Kind): CompletableFuture<Unit> {
        val future = CompletableFuture<Unit>()
        problemAsking(device)?.let {
            future.completeExceptionally(it)
            return future
        }
        if (send(device, ALLOW, Allowing.serializer(), Allowing(kind))) future.complete(Unit)
        else future.completeExceptionally(LiveError(LiveError.Code.AWAY, "${name(device)} is away."))
        return future
    }

    override fun allowHere(kind: Kind): Boolean {
        val host = host ?: return false
        val allowed = runCatching { host.allow(kind) }.getOrDefault(false)
        offerChanged()
        return allowed
    }

    /**
     * Another device of the garden asked for what [message]'s kind needs here: the person here is
     * asked. At most once a day for each kind, whoever asks (security #23): someone tired of the
     * system's question could allow it just to make it stop.
     */
    private fun allowAsked(from: String, message: Allowing) {
        val host = host ?: return
        if (!seldom("any" to "allow ${message.kind}", ALLOW_EVERY_MS)) return
        hostTurn.execute {
            runCatching { host.allow(message.kind) }
            offerChanged()
        }
    }

    override fun invite(device: String, request: Request): CompletableFuture<Unit> {
        val future = CompletableFuture<Unit>()
        problemAsking(device)?.let {
            future.completeExceptionally(it)
            return future
        }
        if (!sharing(request.kind) || request.kind !in ownOffer().sends) {
            future.completeExceptionally(LiveError(LiveError.Code.NOT_OFFERED, switchedOff(request.kind)))
            return future
        }
        // The person here chose this: when [device] asks for it back, they aren't asked again.
        later { invitations[device to request.kind] = System.currentTimeMillis() to request.control }
        ask(Opening(device, future)) { id -> encode(INVITE, Inviting.serializer(), Inviting(id, request)) }
        return future
    }

    /**
     * [from] asks this device to watch it. It is answered at once, and then asked back as any
     * session is, so the asking can take its own time without the invitation timing out.
     */
    private fun invited(from: String, message: Inviting) {
        val request = message.request
        if (host == null || request.kind !in ownOffer().shows) {
            return refuse(from, message.id, LiveError(LiveError.Code.NOT_OFFERED, "$selfName can't show ${thing(request.kind).replace("its ", "")} from ${name(from)}."))
        }
        // A window opens here for it: not one after another (security #23).
        if (!seldom(from to "invite", inviteEveryMs)) return refuse(from, message.id, LiveError(LiveError.Code.BUSY, "$selfName was asked a moment ago. Try again in a minute."))
        send(from, DONE, Done.serializer(), Done(message.id))
        val output = if (request.video == null) Output.NONE else Output.WINDOW
        start(from, request, output)
    }

    private fun done(from: String, message: Done) {
        val ask = asks[message.id] as? Opening ?: return
        if (ask.device != from) return
        asks.remove(message.id)
        ask.timeout?.cancel(false)
        outside { ask.future.complete(Unit) }
    }

    // ---- This device's offer and switches ----------------------------------------------------------

    override fun offer(device: String): Offer? = offers[device]

    override fun ownOffer(): Offer {
        val host = host ?: return Offer()
        val offer = runCatching { host.offer() }.getOrNull() ?: return Offer()
        // A kind switched off isn't offered at all, as a category switched off isn't on the pages.
        return offer.copy(
            version = Offer.VERSION,
            sends = offer.sends.filter(::sharing).toSet(),
            needs = offer.needs.filterKeys(::sharing),
            separate = offer.separate && separateAllowed,
            // A watcher that wants to use this device is told what to do here first: the host's
            // words when its system needs something, else the switch's.
            controlNeeds = when {
                !offer.control -> offer.controlNeeds
                !switches.control -> controlSwitchedOff()
                else -> null
            },
        )
    }

    private fun controlSwitchedOff(): String = "To use it from here, turn on “Let my devices use it” on $selfName."

    override fun sharing(kind: Kind): Boolean = switches.shared(kind)

    override fun share(kind: Kind, on: Boolean) {
        if (!switches.share(kind, on)) return
        later {
            if (!on) for (session in live.values.filter { it.sending && it.kind == kind }) finish(session, switchedOff(kind), peer = true, host = true)
            broadcast()
        }
    }

    override var separateAllowed: Boolean
        get() = switches.separate
        set(value) {
            if (!switches.separate(value)) return
            later {
                if (!value) {
                    val made = live.values.filter { it.sending && it.kind == Kind.SCREEN && it.request.display == Request.NEW_DISPLAY }
                    for (session in made) finish(session, "Separate screens are switched off on $selfName.", peer = true, host = true)
                }
                broadcast()
            }
        }

    override var controlAllowed: Boolean
        get() = switches.control
        set(value) {
            if (!switches.control(value)) return
            later {
                // Switched off: whoever is using this device now stops.
                if (!value) {
                    for (session in live.values.filter { it.sending && it.request.control }) {
                        finish(session, "Using $selfName from another device is switched off there.", peer = true, host = true)
                    }
                }
                // The offer's words for a watcher that wants to use it change with the switch.
                broadcast()
            }
        }

    override var askEveryTime: Boolean
        get() = switches.askEvery
        set(value) {
            switches.askEvery(value)
        }

    override fun allowedDevices(): Map<String, Set<String>> = switches.allowed()

    override fun forget(device: String?) = switches.forget(device)

    override val questions: List<Question> get() = questionsNow

    override fun answer(question: String, allow: Boolean) {
        later { answered(question, allow) }
    }

    /** The host's offer changed (a permission given, the helper set up): tells the garden. */
    fun offerChanged() {
        later { broadcast() }
    }

    /** Says this device's offer to every member linked, if it changed since it was last said. */
    private fun broadcast() {
        val offer = ownOffer()
        if (offer == lastSaid) return
        lastSaid = offer
        for (device in here) if (send(device, OFFER, Offer.serializer(), offer)) unheard -= device else unheard += device
    }

    // ---- The screens' side ---------------------------------------------------------------------------

    override val sessions: List<Session> get() = snapshot

    override fun listen(listener: LiveListener): Closeable {
        listeners += listener
        return Closeable { listeners -= listener }
    }

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable = host?.preview(session, frames) ?: Closeable {}

    override fun control(session: String, message: JsonObject) {
        val host = host ?: return
        // The sessions are the turn's to read.
        later {
            if (session in live) runCatching { hostTurn.execute { runCatching { host.control(session, message) } } }
        }
    }

    /** A control message the other end of [session] sent, which the host doesn't handle itself: to the screens. */
    fun controlled(session: String, message: JsonObject) {
        later { if (session in live) tell { it.control(session, message) } }
    }

    override fun close() {
        if (closed) return
        closed = true
        // The other ends hear the sessions end, as they would if the person stopped each one.
        runCatching {
            turn.submit {
                for (session in live.values.toList()) finish(session, null, peer = true, host = true)
                for (ask in asks.values) {
                    ask.timeout?.cancel(false)
                    fail(ask, LiveError(LiveError.Code.FAILED, "OpenGarden is closing."))
                }
                asks.clear()
                for (waiting in pending.values) waiting.timeout?.cancel(false)
                pending.clear()
                questionsPublished()
            }.get(3, TimeUnit.SECONDS)
        }
        turn.shutdownNow()
        hostTurn.shutdown()
        runCatching { hostTurn.awaitTermination(3, TimeUnit.SECONDS) }
        telling.shutdown()
    }

    // ---- Bits --------------------------------------------------------------------------------------

    /** Runs [block] on the turn; false if the service has closed. */
    private fun later(block: () -> Unit): Boolean = runCatching {
        turn.execute { runCatching(block) }
        true
    }.getOrDefault(false)

    private fun tell(what: (LiveListener) -> Unit) {
        runCatching { telling.execute { for (listener in listeners) runCatching { what(listener) } } }
    }

    private fun <T> encode(type: Int, serializer: KSerializer<T>, value: T): ByteArray =
        byteArrayOf(type.toByte()) + Live17.json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)

    private fun <T> send(to: String, type: Int, serializer: KSerializer<T>, value: T): Boolean =
        runCatching { member.send(to, CHANNEL, encode(type, serializer, value)) }.getOrDefault(false)

    private fun <T> read(text: String, serializer: KSerializer<T>): T? = runCatching { Live17.json.decodeFromString(serializer, text) }.getOrNull()

    /**
     * Features can miss a link coming or going: what this one believes is checked against the
     * garden's own state, and a difference seen twice running is taken as true. An offer that
     * couldn't go is said again.
     */
    private fun reconcile() {
        for (id in unheard.toList()) {
            if (id !in here) unheard -= id else if (say(id)) unheard -= id
        }
        val linked = member.state.linked
        val seen = HashSet<String>()
        for (id in here + linked) {
            if ((id in here) == (id in linked)) continue
            seen += id
            val times = (differs[id] ?: 0) + 1
            if (times < 2) {
                differs[id] = times
                continue
            }
            differs -= id
            val now = member.state.linked
            if (id in now && id !in here) linked(id) else if (id !in now && id in here) unlinked(id)
        }
        differs.keys.retainAll(seen)
    }

    /** Linked as this feature has heard, or as the garden says: either may hear first. */
    private fun isLinked(device: String): Boolean = device in here || device in member.state.linked

    private val selfName: String get() = member.state.self?.name ?: "This device"

    /** What the person calls [device]: "Pixel 10 Pro". */
    private fun name(device: String): String = member.state.devices.firstOrNull { it.id == device }?.name ?: "That device"

    private fun switchedOff(kind: Kind): String =
        if (kind == Kind.CAMERA) "The camera is switched off on $selfName." else "Screen sharing is switched off on $selfName."

    companion object {
        const val CHANNEL = 17

        private const val OFFER = 1
        private const val REQUEST = 2
        private const val GRANT = 3
        private const val REFUSE = 4
        private const val STOP = 5
        private const val OPEN = 6
        private const val DONE = 7
        private const val INVITE = 8
        private const val ALLOW = 9
        private const val WAIT = 10

        /** What is shown of this device, and so asked about first: its screen, an app's picture, its camera. */
        private val ASKED = setOf(Kind.SCREEN, Kind.COMPUTER, Kind.APP, Kind.CAMERA)

        /** How long the person here has to answer a question; then it is a no. */
        const val ASKED_MS = 60_000L

        /** How long after this device invites another, the request that comes back needs no question. */
        private const val INVITED_MS = 60_000L

        /** After a no, the same device isn't asked again for this long (no question after question). */
        private const val QUIET_AFTER_NO_MS = 15_000L

        /** How often another device may bring up the system's question for what a kind needs here. */
        private const val ALLOW_EVERY_MS = 24 * 60 * 60 * 1000L

        /** How often a device may open a window here by inviting this one to watch. */
        private const val INVITE_EVERY_MS = 60_000L

        /** How often a device may open a link here. */
        private const val OPEN_EVERY_MS = 5_000L

        private const val ANSWER_MS = 20_000L
        private const val RECONCILE_S = 3L

        /** Switched on until the person switches them off: the Screen switch. The Camera switch starts off. */
        private val ON_AT_FIRST = setOf(Kind.SCREEN, Kind.APP, Kind.COMPUTER)

        /**
         * For a new install, before its live sessions first run in [folder]: [kinds] start
         * switched off, whatever they would be otherwise (a phone's Screen switch, for Google
         * Play's rules). An install from before keeps the switches it has.
         */
        fun startOff(folder: File, kinds: Set<Kind>) = Switches.startOff(folder, kinds)

        /** What a device sends of [kind], in a sentence: "Pixel 10 Pro can't send its screen." */
        private fun thing(kind: Kind): String = when (kind) {
            Kind.SCREEN, Kind.COMPUTER -> "its screen"
            Kind.APP -> "an app's sound"
            Kind.CAMERA -> "its camera"
        }

        private fun noun(kind: Kind, article: Boolean = false): String = when (kind) {
            Kind.SCREEN, Kind.COMPUTER -> if (article) "a screen" else "screen"
            Kind.APP -> if (article) "an app" else "app"
            Kind.CAMERA -> if (article) "a camera" else "camera"
        }

        /**
         * What OPEN takes: a web link, or one of OpenGarden's own (`opengarden://live/watch…`,
         * `opengarden://downloads/…`), which the app handles itself and never hands the system.
         */
        private fun web(url: String): Boolean {
            val scheme = url.substringBefore(':', "").lowercase()
            return (scheme == "https" || scheme == "http" || scheme == "opengarden") && url.length <= 8192
        }

        private fun names(descriptor: SerialDescriptor): Set<String> = (0 until descriptor.elementsCount).map(descriptor::getElementName).toSet()

        /**
         * An offer as heard. A newer version's may name kinds, codecs or cameras this one doesn't
         * know: those are left out, and the rest is used, rather than the whole being dropped.
         */
        internal fun readOffer(text: String): Offer? {
            val whole = runCatching { Wire.json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            runCatching { return Live17.json.decodeFromJsonElement(Offer.serializer(), whole) }
            val kinds = names(Kind.serializer().descriptor)
            val codecs = names(Codec.serializer().descriptor)
            val facings = names(Facing.serializer().descriptor)
            fun known(element: kotlinx.serialization.json.JsonElement?, allowed: Set<String>) =
                (element as? JsonPrimitive)?.contentOrNull in allowed
            val fields = whole.toMutableMap()
            for ((field, allowed) in listOf("sends" to kinds, "shows" to kinds, "encodes" to codecs, "decodes" to codecs)) {
                (fields[field] as? JsonArray)?.let { list -> fields[field] = JsonArray(list.filter { known(it, allowed) }) }
            }
            (fields["needs"] as? JsonObject)?.let { needs -> fields["needs"] = JsonObject(needs.filterKeys { it in kinds }) }
            (fields["cameras"] as? JsonArray)?.let { list -> fields["cameras"] = JsonArray(list.filter { known((it as? JsonObject)?.get("facing"), facings) }) }
            return runCatching { Live17.json.decodeFromJsonElement(Offer.serializer(), JsonObject(fields)) }.getOrNull()
        }
    }

    /**
     * Channel 17's JSON: as the pages' ([Wire.json]), but a null is written as null. Without that,
     * a sound-only request (`video: null`) was read back as the default picture, since a field
     * that isn't there takes its default.
     */
    private object Live17 {
        val json = kotlinx.serialization.json.Json(Wire.json) { explicitNulls = true }
    }

    /** This device's switches, kept in [folder] between runs. */
    private class Switches(folder: File) {
        companion object {
            const val SEE = "see"
            const val USE = "use"
            private const val FILE = "switches.json"

            fun startOff(folder: File, kinds: Set<Kind>) {
                val file = File(folder, FILE)
                if (file.exists() || kinds.isEmpty()) return
                folder.mkdirs()
                file.writeText(Wire.json.encodeToString(Saved.serializer(), Saved(shared = kinds.associateWith { false })))
            }
        }

        @Serializable
        private data class Saved(
            val shared: Map<Kind, Boolean> = emptyMap(),
            val separate: Boolean = false,
            /** Other devices may use this one (Live.controlAllowed). */
            val control: Boolean = false,
            /** Ask every time (Live.askEveryTime). */
            val askEvery: Boolean = false,
            /** Devices allowed without asking again: "see", and "use" if also to use it. */
            val allowed: Map<String, Set<String>> = emptyMap(),
        )

        private val file = File(folder, FILE)
        private var saved: Saved = runCatching { Wire.json.decodeFromString(Saved.serializer(), file.readText()) }.getOrDefault(Saved())

        @Synchronized
        fun shared(kind: Kind): Boolean = saved.shared[kind] ?: (kind in ON_AT_FIRST)

        /** True if that was a change. */
        @Synchronized
        fun share(kind: Kind, on: Boolean): Boolean {
            if (shared(kind) == on) return false
            saved = saved.copy(shared = saved.shared + (kind to on))
            save()
            return true
        }

        val separate: Boolean @Synchronized get() = saved.separate

        val control: Boolean @Synchronized get() = saved.control

        /** True if that was a change. */
        @Synchronized
        fun control(on: Boolean): Boolean {
            if (saved.control == on) return false
            saved = saved.copy(control = on)
            save()
            return true
        }

        val askEvery: Boolean @Synchronized get() = saved.askEvery

        @Synchronized
        fun askEvery(on: Boolean) {
            if (saved.askEvery == on) return
            saved = saved.copy(askEvery = on)
            save()
        }

        /** Whether [device] was allowed to see this device, and to use it if [use]. */
        @Synchronized
        fun allows(device: String, use: Boolean): Boolean {
            val scopes = saved.allowed[device] ?: return false
            return SEE in scopes && (!use || USE in scopes)
        }

        @Synchronized
        fun allow(device: String, use: Boolean) {
            val scopes = saved.allowed[device].orEmpty() + SEE + (if (use) setOf(USE) else emptySet())
            saved = saved.copy(allowed = saved.allowed + (device to scopes))
            save()
        }

        @Synchronized
        fun allowed(): Map<String, Set<String>> = saved.allowed

        @Synchronized
        fun forget(device: String?) {
            saved = saved.copy(allowed = if (device == null) emptyMap() else saved.allowed - device)
            save()
        }

        @Synchronized
        fun separate(on: Boolean): Boolean {
            if (saved.separate == on) return false
            saved = saved.copy(separate = on)
            save()
            return true
        }

        private fun save() {
            val fresh = File(file.parentFile, file.name + ".new")
            runCatching {
                file.parentFile.mkdirs()
                fresh.writeText(Wire.json.encodeToString(Saved.serializer(), saved))
                Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }.onFailure { fresh.delete() }
        }
    }
}
