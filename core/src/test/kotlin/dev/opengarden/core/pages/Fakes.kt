package dev.opengarden.core.pages

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Invite
import dev.opengarden.core.Member
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Made-up sources and a garden of devices on this machine's loopback, for the pages tests. */

/** Files in a real folder of the test's, with counters for what was asked. */
class FakeFiles(val root: File) : FilesSource {
    @Volatile var ready = true
    /** Milliseconds to wait per 64 KiB read: a slow disk, so a transfer can be caught part way. */
    @Volatile var slowMs = 0L
    val thumbnails = AtomicInteger()
    val bytesRead = AtomicLong()
    @Volatile var failNext: Exception? = null

    val download = File(root, "Download").apply { mkdirs() }
    val documents = File(root, "Documents").apply { mkdirs() }

    override fun readiness() = if (ready) Readiness.READY to null else Readiness.NEEDS_PERMISSION to "Files need All files access on the phone"
    override fun abilities() = setOf(Abilities.WRITE)
    override fun roots() = listOf(Root(download.path, "Download"), Root(documents.path, "Documents"))

    @Volatile var listDelayMs = 0L

    val lists = AtomicInteger()

    override fun list(path: String, sort: Sort, cursor: String?, limit: Int): Page<FileEntry> {
        lists.incrementAndGet()
        failNext?.let { failNext = null; throw it }
        if (listDelayMs > 0) Thread.sleep(listDelayMs)
        val all = File(path).listFiles().orEmpty().sortedWith(compareBy({ !it.isDirectory }, { it.name })).map(::entry)
        val from = cursor?.toInt() ?: 0
        val to = minOf(all.size, from + limit)
        return Page(all.subList(from, to), next = if (to < all.size) to.toString() else null, total = all.size)
    }

    override fun stat(path: String) = File(path).takeIf { it.exists() }?.let(::entry) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "It isn't there any more.")

    override fun thumbnail(path: String, size: Int): ByteArray? {
        thumbnails.incrementAndGet()
        return "thumb of ${File(path).name} at $size".toByteArray()
    }

    override fun read(path: String, offset: Long): InputStream {
        val input = File(path).inputStream()
        input.skip(offset)
        return object : FilterInputStream(input) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (slowMs > 0) Thread.sleep(slowMs)
                val n = super.read(b, off, minOf(len, 64 * 1024))
                if (n > 0) bytesRead.addAndGet(n.toLong())
                return n
            }
        }
    }

    /** Milliseconds to wait per write: a slow disk on the receiving end. */
    @Volatile var slowWriteMs = 0L
    val bytesWritten = AtomicLong()
    /** The names of files received, in the order they were put in place. */
    val committed = CopyOnWriteArrayList<String>()

    override fun write(name: String, size: Long, mime: String?, to: Destination, folder: String?): Incoming {
        val dir = if (to == Destination.FOLDER) File(folder!!) else download
        val partial = File(dir, ".$name.${System.nanoTime()}.incoming")
        val file = partial.outputStream()
        return object : Incoming {
            override val stream = object : java.io.OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (slowWriteMs > 0) Thread.sleep(slowWriteMs)
                    file.write(b, off, len)
                    bytesWritten.addAndGet(len.toLong())
                }
                override fun close() = file.close()
            }
            override fun commit(): FileEntry {
                stream.close()
                val placed = Names.free(dir, name)
                partial.renameTo(placed)
                committed += placed.name
                return entry(placed)
            }
            override fun abort() {
                runCatching { stream.close() }
                partial.delete()
            }
        }
    }

    private fun entry(file: File) = FileEntry(file.path, file.name, file.isDirectory, if (file.isDirectory) 0 else file.length(), file.lastModified(), thumbnail = file.name.endsWith(".jpg"))
}

class FakeOverview(@Volatile var now: Overview = Overview(battery = 78, charging = true, system = "Android 17", network = Network.WIFI)) : OverviewSource {
    val rings = AtomicInteger()
    override fun abilities() = setOf(Abilities.RING)
    override fun overview() = now
    override fun ring() { rings.incrementAndGet() }
}

class FakeContacts(count: Int) : ContactsSource {
    @Volatile var ready = true
    private val all = (1..count).map { Contact(id = "c$it", name = "Person %04d".format(it), photo = it % 2 == 0) }
    override fun readiness() = if (ready) Readiness.READY to null else Readiness.NEEDS_PERMISSION to "Contacts need a permission on the phone"
    override fun list(query: String?, cursor: String?, limit: Int): Page<Contact> {
        val from = cursor?.toInt() ?: 0
        val to = minOf(all.size, from + limit)
        return Page(all.subList(from, to), next = if (to < all.size) to.toString() else null, total = all.size)
    }
    override fun photo(id: String, size: Int): ByteArray? = "photo $id".toByteArray()
}

class FakePhotos : PhotosSource {
    val bytes = ConcurrentHashMap<String, ByteArray>()
    val received = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    override fun abilities() = setOf(Abilities.WRITE)
    override fun albums() = listOf(Album("camera", "Camera", bytes.size))
    override fun list(album: String?, cursor: String?, limit: Int) = Page(bytes.keys.sorted().map { Photo(it, size = bytes[it]!!.size.toLong(), mime = "image/jpeg") })
    override fun thumbnail(id: String, size: Int) = bytes[id]?.copyOf(16)
    override fun preview(id: String, maxSide: Int) = bytes[id] ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "No such photo.")
    override fun read(id: String, offset: Long): InputStream = (bytes[id] ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "No such photo.")).inputStream().also { it.skip(offset) }
    override fun stat(id: String) = Photo(id, size = bytes[id]?.size?.toLong(), taken = 1000)
    override fun write(name: String, size: Long, mime: String?): Incoming {
        val out = java.io.ByteArrayOutputStream()
        return object : Incoming {
            override val stream = out
            override fun commit(): FileEntry {
                received += name to out.toByteArray()
                return FileEntry("gallery/$name", name, size = size)
            }
            override fun abort() {}
        }
    }
}

class FakeNotifications : NotificationsSource {
    val notes = CopyOnWriteArrayList<Note>()
    val dismissed = CopyOnWriteArrayList<String>()
    override fun abilities() = setOf(Abilities.REPLY)
    override fun list() = notes.toList()
    override fun icon(app: String) = "icon $app".toByteArray()
    override fun dismiss(key: String) { dismissed += key }
    override fun reply(key: String, action: Int, text: String) {}
    override fun action(key: String, action: Int) {}
}

class FakeMessages : MessagesSource {
    val sent = CopyOnWriteArrayList<Pair<String?, List<ByteArray>>>()
    /** Who each text was sent for: the asking device's id and name. */
    val senders = CopyOnWriteArrayList<Pair<String, String>>()
    /** Each time it was told whether a page watches it. */
    val watched = CopyOnWriteArrayList<Boolean>()
    override fun watched(watched: Boolean) { this.watched += watched }
    override fun sendFor(device: String, name: String, conversation: String?, to: List<String>, text: String?, attachments: List<File>): Message {
        senders += device to name
        return super.sendFor(device, name, conversation, to, text, attachments)
    }
    override fun conversations(cursor: String?, limit: Int) = Page(listOf(Conversation("t1", "Mum", snippet = "Made your favourite", last = 5)))
    override fun thread(conversation: String, before: String?, limit: Int) = Page(listOf(Message("m1", conversation, text = "Made your favourite")))
    override fun send(conversation: String?, to: List<String>, text: String?, attachments: List<File>): Message {
        sent += text to attachments.map { it.readBytes() }
        return Message("m2", conversation ?: "new", text = text, delivery = Delivery.SENDING)
    }
    override fun markRead(conversation: String) {}
    override fun attachment(id: String, offset: Long): InputStream = ByteArray(0).inputStream()
}

/** A garden member on loopback whose finding the test does by hand, with device pages. */
class TestDevice(
    val name: String,
    val kind: DeviceKind,
    val home: File = Files.createTempDirectory("pages").toFile(),
    val makeSources: (File) -> Sources = { Sources.NONE },
) : Member.Platform, Closeable {
    override val folder: File get() = home
    @Volatile private var found: ((String, List<String>, Int) -> Unit)? = null

    override fun describe(id: String, joined: Long) = DeviceRecord(id = id, kind = kind, name = name)
    override fun addresses() = listOf("127.0.0.1")
    override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery {
        this.found = found
        return object : Member.Discovery {
            override fun known() = emptyMap<String, Pair<List<String>, Int>>()
            override fun close() {}
        }
    }

    lateinit var member: Member
    lateinit var services: DeviceServices
    lateinit var sources: Sources
    val id: String get() = member.state.selfId
    val pages: DevicePages get() = services.pages

    fun open(): TestDevice {
        member = Member(this)
        sources = makeSources(home)
        services = DeviceServices(member, sources, File(home, "pages"))
        member.add(services)
        services.downloads = File(home, "Downloads").apply { mkdirs() }
        eventually("the garden is read") { member.state.inGarden != null }
        return this
    }

    /** The port its node listens on. */
    val port: Int get() = member.nodePort

    /** Links to [other] at [port] (its own, or a proxy's in front of it). */
    fun reach(other: TestDevice, port: Int = other.port) {
        found?.invoke(other.id, listOf("127.0.0.1"), port)
    }

    /** Closes the app, as if it quit; [open] again starts it from the same folder. */
    override fun close() {
        runCatching { services.close() }
        runCatching { member.close() }
    }
}

fun eventually(what: String, seconds: Int = 10, check: () -> Boolean) {
    val until = System.currentTimeMillis() + seconds * 1000
    while (System.currentTimeMillis() < until) {
        if (check()) return
        Thread.sleep(20)
    }
    throw AssertionError("never happened: $what")
}

fun <T> CompletableFuture<T>.await(seconds: Long = 10): T = try {
    get(seconds, TimeUnit.SECONDS)
} catch (e: ExecutionException) {
    throw e.cause ?: e
}

fun <T> CompletableFuture<T>.failure(seconds: Long = 10): ServiceError {
    val error = try {
        get(seconds, TimeUnit.SECONDS)
        null
    } catch (e: ExecutionException) {
        e.cause
    }
    return error as? ServiceError ?: throw AssertionError("expected a ServiceError, got ${error ?: "an answer"}")
}

/** A TCP relay between a member and the port it listens on, so a test can cut the link. */
class Proxy(private val target: Int, private val bytesPerSecond: Long = 0) : Closeable {
    private val server = dev.opengarden.core.Listening.on()
    private val sockets = CopyOnWriteArrayList<Socket>()
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true, name = "proxy") {
            while (!server.isClosed) {
                val a = runCatching { server.accept() }.getOrNull() ?: break
                val b = runCatching { Socket("127.0.0.1", target) }.getOrNull() ?: run { a.close(); null } ?: continue
                sockets += a
                sockets += b
                pipe(a, b)
                pipe(b, a)
            }
        }
    }

    private fun pipe(from: Socket, to: Socket) = thread(isDaemon = true, name = "proxy-pipe") {
        runCatching {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
                // As slow as a real network would be, if asked.
                if (bytesPerSecond > 0) java.util.concurrent.locks.LockSupport.parkNanos(n * 1_000_000_000L / bytesPerSecond)
            }
        }
        runCatching { from.close() }
        runCatching { to.close() }
    }

    /** Drops every connection through it, as Wi-Fi going would. */
    fun cut() {
        for (socket in sockets) runCatching { socket.close() }
        sockets.clear()
    }

    override fun close() {
        cut()
        runCatching { server.close() }
    }
}
