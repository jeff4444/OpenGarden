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

package dev.opengarden.core.pages

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Every copy, in both directions, for every screen: the transfer engine. Each one is written to
 * [folder] before it starts and whenever it changes, so it survives the app closing, the link
 * dropping and the other device going away; one for a device that's away waits for it, and starts
 * by itself when it links.
 *
 * Two run at a time per device pair, the smaller first, so a big video doesn't hold up a quick
 * photo for ever. A copy that stops part way carries on from the last piece once it can, after
 * checking the file's size and modified time haven't changed; it is written into a hidden partial
 * file beside where it lands, renamed into place once its SHA-256 matches. A name that's taken
 * becomes "name (2).ext", never an overwrite.
 *
 * A copy between two other devices (Mac arranging phone to PC) is run by the device that has the
 * file, as a "relay" in its own engine; the arranging device only follows its progress.
 */
internal class Engine(
    private val link: Link,
    private val client: Client,
    private val server: Server,
    private val folder: File,
    private val timer: ScheduledExecutorService,
    private val linked: () -> Set<String>,
    private val downloads: () -> File,
) : Transfers, Server.Relays {

    enum class Kind { SEND, FETCH, COPY, RELAY }

    @Serializable
    data class What(val kind: String, val key: String) {
        fun remote(): Remote = when (kind) {
            "photo" -> Remote.PhotoOf(key)
            "attachment" -> Remote.AttachmentOf(key)
            else -> Remote.FileAt(key)
        }

        companion object {
            fun of(remote: Remote) = when (remote) {
                is Remote.FileAt -> What("file", remote.path)
                is Remote.PhotoOf -> What("photo", remote.id)
                is Remote.AttachmentOf -> What("attachment", remote.id)
            }
        }
    }

    /** One transfer as it is kept on disk. */
    @Serializable
    data class Job(
        val id: String,
        val kind: Kind,
        /** SEND and RELAY: where it goes. FETCH: where it comes from. COPY: where it goes. */
        val device: String,
        val name: String,
        val size: Long,
        val done: Long = 0,
        val state: Transfer.State = Transfer.State.QUEUED,
        val problem: String? = null,
        val created: Long = System.currentTimeMillis(),
        // SEND: the file here, as it was when queued.
        val file: String? = null,
        val fileModified: Long = 0,
        val mime: String? = null,
        val destination: Destination = Destination.DOWNLOADS,
        val folder: String? = null,
        // FETCH, COPY and RELAY: what, on the device that has it.
        val what: What? = null,
        val into: String? = null,
        val partial: String? = null,
        val remoteSize: Long? = null,
        val remoteModified: Long? = null,
        val local: String? = null,
        /** COPY: the device that has the file. */
        val from: String? = null,
        /** RELAY: the device that arranged it, which hears its progress. */
        val asker: String? = null,
        /** How many times it started again from nothing (a SHA-256 that didn't match). */
        val restarts: Int = 0,
        /** How many times in a row the other device was too busy. */
        val busy: Int = 0,
        /** SEND and RELAY: start again from nothing on the next go. */
        val fresh: Boolean = false,
        /** COPY: what to tell [from] when it is back ("pause", "resume", "cancel"). */
        val tell: String? = null,
        /** COPY: [from] has it and is telling this device how it goes, for as long as they stay linked. */
        val attached: Boolean = false,
    ) {
        val final: Boolean get() = state == Transfer.State.DONE || state == Transfer.State.FAILED || state == Transfer.State.CANCELLED

        /** The device this one needs linked to run. */
        val needs: String get() = if (kind == Kind.COPY) from!! else device
    }

    @Serializable private data class Saved(val jobs: List<Job> = emptyList())

    private val file = File(folder, "transfers.json")
    private val jobs = LinkedHashMap<String, Job>()
    private val runners = Executors.newCachedThreadPool { Thread(it, "pages-transfer").apply { isDaemon = true } }

    /** A transfer that is running, and how to stop it. */
    private class Run {
        @Volatile var stop: ((Stopped.Why) -> Unit)? = null
        @Volatile var stopped: Stopped.Why? = null
        fun halt(why: Stopped.Why) {
            stopped = why
            stop?.invoke(why)
        }
    }
    private val running = HashMap<String, Run>()
    private var savedAt = 0L
    private var toldAt = 0L
    private var telling = false
    private val relayToldAt = HashMap<String, Long>()

    init {
        folder.mkdirs()
        val saved = runCatching { Wire.json.decodeFromString<Saved>(file.readText()).jobs }.getOrDefault(emptyList())
        for (job in saved) {
            // What was running when the app closed carries on when its device is here.
            jobs[job.id] = if (job.state == Transfer.State.RUNNING) job.copy(state = Transfer.State.QUEUED) else job
        }
        timer.scheduleWithFixedDelay({ runCatching { schedule() } }, 30, 30, TimeUnit.SECONDS)
    }

    // ---- Transfers ----------------------------------------------------------------------------

    override val all: List<Transfer>
        get() = synchronized(this) { jobs.values.filter { it.kind != Kind.RELAY }.map(::shown) }

    override fun send(device: String, files: List<File>, to: Destination, folder: String?): List<Transfer> {
        val made = files.map { file ->
            Job(
                id = UUID.randomUUID().toString(), kind = Kind.SEND, device = device, name = Names.safe(file.name), size = file.length(),
                file = file.absolutePath, fileModified = file.lastModified(), mime = mime(file.name), destination = to, folder = folder,
            )
        }
        add(made)
        return synchronized(this) { made.map { shown(jobs[it.id] ?: it) } }
    }

    override fun fetch(device: String, what: Remote, name: String, size: Long, into: File?): Transfer {
        val job = Job(id = UUID.randomUUID().toString(), kind = Kind.FETCH, device = device, name = Names.safe(name), size = size, what = What.of(what), into = (into ?: downloads()).absolutePath)
        add(listOf(job))
        return synchronized(this) { shown(jobs[job.id] ?: job) }
    }

    override fun copy(from: String, what: Remote, name: String, size: Long, to: String, destination: Destination, folder: String?): Transfer {
        val job = Job(id = UUID.randomUUID().toString(), kind = Kind.COPY, device = to, from = from, name = Names.safe(name), size = size, what = What.of(what), destination = destination, folder = folder)
        add(listOf(job))
        return synchronized(this) { shown(jobs[job.id] ?: job) }
    }

    override fun pause(id: String) {
        val job = synchronized(this) { jobs[id] } ?: return
        if (job.final || job.state == Transfer.State.PAUSED) return
        if (job.kind == Kind.COPY) control(job, "pause")
        update(id) { it.copy(state = Transfer.State.PAUSED) }
        stop(id, Stopped.Why.PAUSED)
    }

    override fun resume(id: String) {
        val job = synchronized(this) { jobs[id] } ?: return
        if (job.state != Transfer.State.PAUSED) return
        if (job.kind == Kind.COPY) control(job, "resume")
        update(id) { it.copy(state = Transfer.State.QUEUED, problem = null, busy = 0) }
        schedule()
    }

    override fun cancel(id: String) {
        val job = synchronized(this) { jobs[id] } ?: return
        if (job.final) return
        if (job.kind == Kind.COPY) control(job, "cancel")
        update(id) { it.copy(state = Transfer.State.CANCELLED) }
        stop(id, Stopped.Why.CANCELLED)
        if (synchronized(this) { id !in running }) job.partial?.let { File(it).delete() }
    }

    override fun retry(id: String) {
        val job = synchronized(this) { jobs[id] } ?: return
        if (job.state != Transfer.State.FAILED && job.state != Transfer.State.CANCELLED) return
        update(id) { it.copy(state = Transfer.State.QUEUED, problem = null, restarts = 0, busy = 0, tell = null, done = if (it.kind == Kind.FETCH && it.partial?.let { p -> File(p).exists() } == true) it.done else 0) }
        schedule()
    }

    override fun clearFinished() {
        synchronized(this) {
            jobs.values.removeAll { it.final && it.kind != Kind.RELAY }
            save(force = true)
        }
        changed(null)
    }

    // ---- Links and devices --------------------------------------------------------------------

    fun linked(device: String) = schedule()

    fun unlinked(device: String) {
        // Those it was running stop by themselves as their streams hear the link went; those
        // waiting their turn wait for it.
        schedule()
    }

    /** The devices something here goes to, comes from, or was arranged by. */
    fun known(): Set<String> = synchronized(this) { jobs.values.flatMap { listOfNotNull(it.device, it.from, it.asker) }.toSet() }

    /** A device taken out of the garden: whatever was on its way to or from it is forgotten. */
    fun forget(device: String) {
        val gone = synchronized(this) { jobs.values.filter { it.device == device || it.from == device || it.asker == device } }
        for (job in gone) {
            stop(job.id, Stopped.Why.CANCELLED)
            job.partial?.let { File(it).delete() }
        }
        synchronized(this) {
            for (job in gone) jobs.remove(job.id)
            save(force = true)
        }
        if (gone.isNotEmpty()) changed(null)
    }

    fun close() {
        runners.shutdownNow()
        synchronized(this) { save(force = true) }
    }

    // ---- Relays: copies this device runs for another --------------------------------------------

    override fun start(asker: String, id: String, what: Remote, name: String, size: Long, to: String, destination: Destination, folder: String?): JsonObject {
        val existing = synchronized(this) { jobs[id] }
        if (existing != null) {
            if (existing.kind != Kind.RELAY || existing.asker != asker) throw ServiceError(ServiceError.Code.FAILED, "That copy is already something else here.")
            tellAsker(existing, force = true)
            return report(existing)
        }
        val job = Job(id = id, kind = Kind.RELAY, device = to, asker = asker, name = name, size = size, what = What.of(what), destination = destination, folder = folder)
        add(listOf(job))
        return report(synchronized(this) { jobs[id] ?: job })
    }

    override fun control(asker: String, id: String, action: String) {
        val job = synchronized(this) { jobs[id] }?.takeIf { it.kind == Kind.RELAY && it.asker == asker } ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That copy isn't here any more.")
        when (action) {
            "pause" -> pause(job.id)
            "resume" -> resume(job.id)
            "cancel" -> cancel(job.id)
        }
    }

    /** What the device running a copy for this one says of it. */
    fun relayHeard(from: String, report: JsonObject) {
        val id = (report["transfer"] as? JsonPrimitive)?.contentOrNull ?: return
        val job = synchronized(this) { jobs[id] }?.takeIf { it.kind == Kind.COPY && it.from == from } ?: return
        if (job.final || job.state == Transfer.State.PAUSED && job.tell != null) return
        val state = Server.enumOf<Transfer.State>((report["state"] as? JsonPrimitive)?.contentOrNull) ?: return
        val done = (report["done"] as? JsonPrimitive)?.longOrNull ?: job.done
        val problem = (report["problem"] as? JsonPrimitive)?.contentOrNull
        update(id, saveNow = state != job.state) { it.copy(state = state, done = done, problem = problem) }
    }

    private fun report(job: Job): JsonObject = Wire.header("transfer" to job.id, "state" to job.state.name, "done" to job.done, "size" to job.size, "problem" to job.problem)

    /** The device that arranged a relay hears how it goes, a few times a second at most. */
    private fun tellAsker(job: Job, force: Boolean = false) {
        val asker = job.asker ?: return
        val now = System.currentTimeMillis()
        synchronized(relayToldAt) {
            if (!force && !job.final && now - (relayToldAt[job.id] ?: 0L) < TELL_EVERY_MS) return
            relayToldAt[job.id] = now
        }
        link.send(asker, Wire.EVENT, Wire.header("e" to "transfer"), report(job).toString().toByteArray(Charsets.UTF_8))
    }

    /** Tells the device running a copy what the person did here, now or once it is back. */
    private fun control(job: Job, action: String) {
        val from = job.from ?: return
        if (!link.linked(from)) {
            update(job.id) { it.copy(tell = action) }
            return
        }
        client.ask(from, "copy.control", Wire.header("transfer" to job.id, "action" to action)).whenComplete { _, error ->
            if (error != null) update(job.id) { it.copy(tell = action) }
        }
    }

    // ---- Running them -------------------------------------------------------------------------

    private fun add(made: List<Job>) {
        synchronized(this) {
            for (job in made) jobs[job.id] = job
            save(force = true)
        }
        changed(null)
        schedule()
    }

    /** Puts each in its right state for who is here, and starts what may start. */
    fun schedule() {
        val here = linked()
        val start = ArrayList<Job>()
        val tellNow = ArrayList<Job>()
        synchronized(this) {
            for (job in jobs.values.toList()) {
                val back = job.needs in here
                if (job.kind == Kind.COPY) {
                    // Followed while the device with the file is linked; waiting for it when not.
                    if (job.final) {
                        if (back && job.tell != null) tellNow += job
                    } else if (!back && (job.attached || job.state != Transfer.State.PAUSED)) {
                        jobs[job.id] = job.copy(attached = false, state = if (job.state == Transfer.State.PAUSED) job.state else Transfer.State.WAITING_FOR_DEVICE)
                    } else if (back && !job.attached && job.id !in running) {
                        start += job
                    }
                    continue
                }
                if (job.final || job.state == Transfer.State.PAUSED || job.state == Transfer.State.RUNNING) continue
                when {
                    !back && job.state == Transfer.State.QUEUED -> jobs[job.id] = job.copy(state = Transfer.State.WAITING_FOR_DEVICE)
                    back && job.state == Transfer.State.WAITING_FOR_DEVICE -> jobs[job.id] = job.copy(state = Transfer.State.QUEUED)
                }
            }
            val queued = jobs.values.filter { it.kind != Kind.COPY && it.state == Transfer.State.QUEUED && it.id !in running }
            for ((device, waiting) in queued.groupBy { it.device }) {
                val busy = jobs.values.count { it.kind != Kind.COPY && it.device == device && it.id in running }
                start += waiting.sortedWith(compareBy<Job>({ if (it.size < 0) Long.MAX_VALUE else it.size }, { it.created })).take((PER_PAIR - busy).coerceAtLeast(0))
            }
            for (job in start) {
                // A copy between two others holds no slot here, and shows what the device with the file says.
                if (job.kind != Kind.COPY) jobs[job.id] = job.copy(state = Transfer.State.RUNNING, problem = null)
                else if (job.state == Transfer.State.WAITING_FOR_DEVICE) jobs[job.id] = job.copy(state = Transfer.State.QUEUED)
                running[job.id] = Run()
            }
            for (job in tellNow) jobs[job.id] = job.copy(tell = null)
            save(force = start.isNotEmpty() || tellNow.isNotEmpty())
        }
        for (job in tellNow) client.ask(job.from!!, "copy.control", Wire.header("transfer" to job.id, "action" to job.tell))
        for (job in start) {
            val run = synchronized(this) { running[job.id] } ?: continue
            runners.execute { go(job.id, run) }
        }
        changed(null)
    }

    private fun go(id: String, run: Run) {
        val job = synchronized(this) { jobs[id] } ?: return
        try {
            when (job.kind) {
                Kind.SEND -> runSend(job, run)
                Kind.FETCH -> runFetch(job, run)
                Kind.RELAY -> runRelay(job, run)
                Kind.COPY -> runCopy(job)
            }
        } catch (e: Throwable) {
            ended(id, run, e)
        } finally {
            synchronized(this) { if (running[id] === run) running.remove(id) }
            schedule()
        }
    }

    private fun runSend(job: Job, run: Run) {
        val file = File(job.file ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "It isn't here any more."))
        if (!file.isFile) throw ServiceError(ServiceError.Code.NOT_FOUND, "${job.name} isn't here any more.")
        // A file that changed since it was queued goes again from the start, as it is now.
        val changed = file.length() != job.size || file.lastModified() != job.fileModified
        if (changed) update(job.id, saveNow = true) { it.copy(size = file.length(), fileModified = file.lastModified(), done = 0) }
        val now = synchronized(this) { jobs[job.id] } ?: return
        val header = Wire.header("transfer" to job.id, "name" to job.name, "size" to now.size, "mime" to job.mime, "to" to job.destination.name, "folder" to job.folder)
        client.push(job.device, file, header, restart = changed || job.fresh, control = { flow -> stopper(run, job.device, flow) }) { done -> progress(job.id, done) }
        finished(job.id) { it.copy(state = Transfer.State.DONE, done = it.size, fresh = false) }
    }

    private fun runRelay(job: Job, run: Run) {
        val what = job.what?.remote() ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
        val (size, modified, open) = server.open(what, job.size.takeIf { it >= 0 })
        val known = if (size >= 0) size else job.size
        if (known < 0) throw ServiceError(ServiceError.Code.FAILED, "${link.selfName} doesn't know how big that is.")
        val changed = job.remoteSize != null && (job.remoteSize != known || job.remoteModified != modified)
        update(job.id, saveNow = true) { it.copy(size = known, remoteSize = known, remoteModified = modified, done = if (changed) 0 else it.done) }
        val header = Wire.header("transfer" to job.id, "name" to job.name, "size" to known, "mime" to mime(job.name), "to" to job.destination.name, "folder" to job.folder)
        client.push(job.device, header, restart = changed || job.fresh, size = known, control = { flow -> stopper(run, job.device, flow) }, progress = { done -> progress(job.id, done) }, open = open)
        finished(job.id) { it.copy(state = Transfer.State.DONE, done = it.size, fresh = false) }
    }

    /** How a running push is stopped: here, and on the other device, which keeps what it has when paused. */
    private fun stopper(run: Run, device: String, flow: Outflow) {
        run.stop = { why ->
            flow.halt(why)
            link.post(device, Wire.CANCEL, Wire.header("s" to flow.s, "keep" to (if (why == Stopped.Why.PAUSED) true else null)))
        }
        run.stopped?.let { run.stop?.invoke(it) }
    }

    private fun runFetch(job: Job, run: Run) {
        val what = job.what?.remote() ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
        val into = File(job.into ?: downloads().absolutePath)
        if (!into.isDirectory && !into.mkdirs()) throw ServiceError(ServiceError.Code.FAILED, "The folder it goes in isn't there.")
        val partial = File(job.partial ?: File(into, ".${job.name}.${job.id.take(8)}.part").path)
        if (job.partial == null) {
            update(job.id, saveNow = true) { it.copy(partial = partial.path) }
            runCatching { partial.createNewFile(); Files.setAttribute(partial.toPath(), "dos:hidden", true) }
        }
        val pulling = client.pull(
            job.device, what, partial, job.remoteSize, job.remoteModified, prefix = null,
            started = { start ->
                update(job.id, saveNow = true) {
                    it.copy(remoteSize = start.size, remoteModified = start.modified, size = if (start.size >= 0) start.size else it.size, done = start.from)
                }
            },
        ) { done -> progress(job.id, done) }
        run.stop = pulling.stop
        run.stopped?.let { pulling.stop(it) }
        try {
            pulling.done.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        // From another device: marked as downloaded before it is anywhere it can be opened.
        Downloaded.mark(partial.toPath())
        // In place, under a name nothing else has.
        while (true) {
            val final = Names.free(into, job.name)
            try {
                Files.move(partial.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: FileAlreadyExistsException) {
                continue
            } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                if (final.exists()) continue
                Files.move(partial.toPath(), final.toPath())
            }
            runCatching { Files.setAttribute(final.toPath(), "dos:hidden", false) }
            if ((job.remoteModified ?: 0) > 0) final.setLastModified(job.remoteModified!!)
            finished(job.id) { it.copy(state = Transfer.State.DONE, done = final.length(), local = final.path, partial = null) }
            return
        }
    }

    private fun runCopy(job: Job) {
        val from = job.from ?: return
        val args = JsonObject(
            Wire.header("transfer" to job.id, "name" to job.name, "size" to job.size, "to" to job.device, "destination" to job.destination.name, "folder" to job.folder) +
                mapOf("what" to Server.remote(job.what!!.remote())),
        )
        val reply = try {
            client.ask(from, "copy.start", args).get(Client.ASK_MS + 5_000, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        val tell = synchronized(this) { jobs[job.id]?.tell }
        update(job.id) { it.copy(attached = true, tell = null) }
        // What the person did here while it was away (or while this was asking) goes to it now.
        if (tell != null) client.ask(from, "copy.control", Wire.header("transfer" to job.id, "action" to tell))
        else relayHeard(from, Wire.json.parseToJsonElement(reply.content.toString(Charsets.UTF_8)) as JsonObject)
    }

    /** What happened to a run that stopped before its end. */
    private fun ended(id: String, run: Run, error: Throwable) {
        val job = synchronized(this) { jobs[id] } ?: return
        // The person paused or cancelled it: it stays as they left it.
        if (job.state == Transfer.State.PAUSED || job.state == Transfer.State.CANCELLED) {
            if (job.state == Transfer.State.CANCELLED) job.partial?.let { File(it).delete() }
            return
        }
        val device = link.name(job.needs)
        val away = !link.linked(job.needs)
        when {
            away || (error is Stopped && error.why == Stopped.Why.GONE) || (error is ServiceError && error.code == ServiceError.Code.AWAY) ->
                update(id, saveNow = true) { it.copy(state = if (link.linked(it.needs)) Transfer.State.QUEUED else Transfer.State.WAITING_FOR_DEVICE) }
            error is Client.Mismatch -> {
                job.partial?.let { File(it).delete() }
                if (job.restarts < 1) {
                    update(id, saveNow = true) { it.copy(state = Transfer.State.QUEUED, restarts = it.restarts + 1, done = 0, remoteSize = null, remoteModified = null, fresh = true) }
                } else {
                    update(id, saveNow = true) { it.copy(state = Transfer.State.FAILED, problem = "It didn't arrive whole. Try again.", done = 0) }
                }
            }
            error is Stopped && error.why == Stopped.Why.STALLED || error is ServiceError && error.code == ServiceError.Code.BUSY -> {
                if (job.busy < BUSY_TRIES) {
                    update(id, saveNow = true) { it.copy(state = Transfer.State.PAUSED, busy = it.busy + 1, problem = "$device is busy; trying again shortly.") }
                    timer.schedule({
                        val now = synchronized(this) { jobs[id] }
                        if (now?.state == Transfer.State.PAUSED && now.busy > 0) {
                            update(id) { it.copy(state = Transfer.State.QUEUED, problem = null) }
                            schedule()
                        }
                    }, BUSY_WAIT_MS, TimeUnit.MILLISECONDS)
                } else {
                    update(id, saveNow = true) { it.copy(state = Transfer.State.FAILED, problem = (error as? ServiceError)?.words ?: "$device stopped taking it in. Try again.") }
                }
            }
            error is ServiceError -> {
                if (error.code == ServiceError.Code.NOT_FOUND && job.kind == Kind.FETCH) job.partial?.let { File(it).delete() }
                update(id, saveNow = true) { it.copy(state = Transfer.State.FAILED, problem = error.words) }
            }
            error is Stopped && error.why == Stopped.Why.CANCELLED ->
                update(id, saveNow = true) { it.copy(state = Transfer.State.FAILED, problem = "It was stopped on $device.") }
            else -> update(id, saveNow = true) { it.copy(state = Transfer.State.FAILED, problem = "Something went wrong with ${job.name}. Try again.") }
        }
    }

    private fun stop(id: String, why: Stopped.Why) {
        val run = synchronized(this) { running[id] } ?: return
        run.halt(why)
    }

    // ---- Keeping and telling ------------------------------------------------------------------

    private fun progress(id: String, done: Long) {
        update(id, saveNow = false) { if (it.state == Transfer.State.RUNNING) it.copy(done = done, busy = 0) else it }
    }

    /** A run that got to its end, unless the person stopped it first. */
    private fun finished(id: String, change: (Job) -> Job) {
        update(id, saveNow = true) { if (it.state == Transfer.State.RUNNING) change(it) else it }
    }

    private fun update(id: String, saveNow: Boolean = true, change: (Job) -> Job) {
        val job = synchronized(this) {
            val old = jobs[id] ?: return
            val new = change(old)
            if (new == old) return
            jobs[id] = new
            save(force = saveNow || new.state != old.state)
            new
        }
        if (job.kind == Kind.RELAY) tellAsker(job, force = job.final)
        changed(job)
    }

    /** Listeners hear what changed, a few times a second at most. */
    private fun changed(job: Job?) {
        if (job?.kind == Kind.RELAY) return
        val wait: Long
        synchronized(this) {
            if (telling) return
            wait = (toldAt + TELL_EVERY_MS - System.currentTimeMillis()).coerceAtLeast(0)
            telling = true
        }
        timer.schedule({
            val now = synchronized(this) {
                telling = false
                toldAt = System.currentTimeMillis()
                jobs.values.filter { it.kind != Kind.RELAY }.map(::shown)
            }
            client.tell { it.transfersChanged(now) }
        }, wait, TimeUnit.MILLISECONDS)
    }

    /** Writes the queue down: at once when something changed state, every few seconds for progress. Call holding the lock. */
    private fun save(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - savedAt < SAVE_EVERY_MS) return
        savedAt = now
        val fresh = File(folder, file.name + ".new")
        runCatching {
            fresh.writeText(Wire.json.encodeToString(Saved(jobs.values.toList())))
            Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { fresh.delete() }
    }

    private fun shown(job: Job) = Transfer(
        id = job.id,
        device = job.device,
        outgoing = job.kind != Kind.FETCH,
        name = job.name,
        size = job.size,
        done = job.done,
        state = job.state,
        problem = job.problem,
        local = job.local?.let(::File),
        from = job.from,
    )

    companion object {
        const val PER_PAIR = 2
        private const val TELL_EVERY_MS = 250L
        private const val SAVE_EVERY_MS = 2_000L
        private const val BUSY_TRIES = 5
        private const val BUSY_WAIT_MS = 5_000L

        /** What a file is, by its name, for the device it goes to. */
        fun mime(name: String): String? {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "dng" -> "image/x-adobe-dng"
                "mp4", "m4v" -> "video/mp4"
                "mov" -> "video/quicktime"
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                "3gp" -> "video/3gpp"
                "pdf" -> "application/pdf"
                "txt" -> "text/plain"
                "m4a" -> "audio/mp4"
                "mp3" -> "audio/mpeg"
                "apk" -> "application/vnd.android.package-archive"
                "zip" -> "application/zip"
                else -> runCatching { java.net.URLConnection.guessContentTypeFromName(name) }.getOrNull()
            }
        }
    }
}
