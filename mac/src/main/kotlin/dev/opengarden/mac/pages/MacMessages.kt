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

package dev.opengarden.mac.pages

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Attachment
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Delivery
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.MessagesSource
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Person
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Service
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlin.concurrent.thread

/**
 * iMessage, through this Mac: what the Messages app keeps in its database
 * (~/Library/Messages/chat.db), read only, and sending through the Messages app itself, so a
 * message is sent by this Mac with the person's Apple ID exactly as if typed there.
 *
 * Reading the database needs Full Disk Access, which only the person can give, in System Settings;
 * sending needs their leave for OpenGarden to control Messages, which macOS asks the first time.
 * Tapbacks, edits, unsending, typing and read receipts need Apple's private parts and aren't here.
 *
 * The database belongs to Messages and changes with macOS: the columns that came later are looked
 * for before they are used, and what can't be read says so in words.
 */
class MacMessages(
    private val layer: Layer,
    chatDb: File,
    home: File,
    private val contacts: MacContacts?,
    private val pages: MacPages,
) : MessagesSource {
    private val db = chatDb.absolutePath
    private val dbPath = chatDb.toPath()

    /** Where Messages keeps attachments: only files in here are ever handed out. */
    private val messagesFolder = File(home, "Library/Messages").toPath().toAbsolutePath().normalize()

    /** Where files to be sent are put first, inside Messages' own folder, where it can always read them. */
    private val outbox = File(home, "Library/Messages/Attachments/OpenGarden")

    private val home = home.absolutePath

    @Volatile private var schema: Schema? = null
    @Volatile private var watching = false
    private var lastRow = 0L
    private var lastStamp = 0L

    override fun readiness(): Pair<Readiness, String?> = when (access()) {
        "denied" -> Readiness.NEEDS_PERMISSION to pages.words.fullDiskAccess()
        else -> Readiness.READY to null
    }

    override fun abilities(): Set<String> = setOf(Abilities.IMESSAGE)

    /** Full Disk Access is only given in System Settings: this opens that pane for the person. */
    internal fun ask() {
        if (access() != "denied") {
            pages.changes.catalogueChanged()
            return
        }
        pages.openSettings("Privacy_AllFiles")
        pages.watchUntilReady(this)
    }

    /** "denied" without Full Disk Access, "missing" on a Mac that has never used Messages, null when it can be read. */
    private fun access(): String? = try {
        FileChannel.open(dbPath, StandardOpenOption.READ).close()
        null
    } catch (_: NoSuchFileException) {
        "missing"
    } catch (e: FileSystemException) {
        if (e is java.nio.file.AccessDeniedException || e.reason?.contains("not permitted") == true) "denied" else "failed"
    } catch (_: Exception) {
        "failed"
    }

    override fun conversations(cursor: String?, limit: Int): Page<Conversation> {
        start()
        val take = limit.coerceIn(1, 200)
        val rows = chats(cursor = Mark.parse(cursor), guid = null, limit = take)
        val next = if (rows.size == take) rows.last().let { Mark(it.long("date") ?: 0, it.long("chat") ?: 0).toString() } else null
        return Page(conversationsOf(rows), next)
    }

    override fun thread(conversation: String, before: String?, limit: Int): Page<Message> {
        start()
        val take = limit.coerceIn(1, 200)
        val mark = Mark.parse(before)
        val s = schema()
        val rows = query(
            """
            SELECT m.ROWID AS id, ${MESSAGE_COLUMNS}, c.guid AS chat
            FROM chat c
            JOIN chat_message_join j ON j.chat_id = c.ROWID
            JOIN message m ON m.ROWID = j.message_id
            LEFT JOIN handle h ON h.ROWID = m.handle_id
            WHERE c.guid = ? ${s.shown("m")}
            ${if (mark != null) "AND (m.date < ? OR (m.date = ? AND m.ROWID < ?))" else ""}
            ORDER BY m.date DESC, m.ROWID DESC
            LIMIT ?
            """,
            listOf(conversation) + (mark?.let { listOf(it.date, it.date, it.row) } ?: emptyList()) + take,
            decode = listOf("body"),
        )
        if (rows.isEmpty() && mark == null && query("SELECT 1 AS found FROM chat WHERE guid = ?", listOf(conversation)).isEmpty()) {
            throw failed(pages.words.gone("conversation"), ServiceError.Code.NOT_FOUND)
        }
        val next = if (rows.size == take) rows.last().let { Mark(it.long("date") ?: 0, it.long("id") ?: 0).toString() } else null
        return Page(messagesOf(rows), next)
    }

    override fun send(conversation: String?, to: List<String>, text: String?, attachments: List<File>): Message {
        val body = text?.trim().orEmpty()
        if (body.isEmpty() && attachments.isEmpty()) throw failed("There's nothing to send.")
        if (conversation == null && to.size != 1) {
            throw failed("A new group can't be started from here. Start it in Messages on ${pages.words.device}.", ServiceError.Code.NOT_OFFERED)
        }
        if (conversation != null && query("SELECT 1 AS found FROM chat WHERE guid = ?", listOf(conversation)).isEmpty()) {
            throw failed(pages.words.gone("conversation"), ServiceError.Code.NOT_FOUND)
        }
        val files = attachments.map(::stage)
        // Messages can take a while to start; it is never asked twice.
        val answer = layer.ask("messages.send", 120) {
            if (conversation != null) put("chat", conversation) else put("to", to.single())
            put("text", body)
            putJsonArray("files") { files.forEach { add(it.absolutePath) } }
        } ?: throw failed(pages.words.noNative())
        when (answer.error) {
            null -> {}
            "denied" -> throw failed(pages.words.sending(), ServiceError.Code.NEEDS_PERMISSION)
            "missing" -> throw failed(pages.words.gone("conversation"), ServiceError.Code.NOT_FOUND)
            else -> throw failed("Messages on ${pages.words.device} couldn't send it.")
        }
        return Message(
            id = "sending-" + UUID.randomUUID(),
            conversation = conversation ?: "",
            text = body.ifEmpty { null },
            at = System.currentTimeMillis(),
            attachments = files.map { Attachment(id = "", mime = MacFiles.mimeOf(it.name) ?: "application/octet-stream", name = it.name, size = it.length()) },
            delivery = Delivery.SENDING,
            service = Service.IMESSAGE,
        )
    }

    /** Messages can't be told something was read from outside it; reading it in Messages on the Mac does that. */
    override fun markRead(conversation: String) {}

    /**
     * A picture of an attachment no bigger than [size], made by QuickLook here (so a HEIC photo or
     * a video arrives as a small JPEG). Null when it has none. For core's attachmentThumbnail.
     */
    fun attachmentPicture(id: String, size: Int): ByteArray? {
        val file = attachmentFile(id)
        if (!MacFiles.thumbnailable(file.fileName.toString())) return null
        return layer.ask("files.thumb", 20) {
            put("path", file.toString())
            put("size", size)
        }?.bytes("data")
    }

    override fun attachmentThumbnail(id: String, size: Int) = attachmentPicture(id, size)

    /** Where Messages keeps an attachment: only ever inside its own folder. */
    private fun attachmentFile(id: String): java.nio.file.Path {
        val row = query("SELECT filename AS file FROM attachment WHERE guid = ?", listOf(id)).firstOrNull()
            ?: throw failed(pages.words.gone("attachment"), ServiceError.Code.NOT_FOUND)
        val path = row.text("file")?.let(::expand) ?: throw failed(pages.words.gone("attachment"), ServiceError.Code.NOT_FOUND)
        val file = File(path).toPath().toAbsolutePath().normalize()
        if (!file.startsWith(messagesFolder)) throw failed(pages.words.gone("attachment"), ServiceError.Code.NOT_FOUND)
        return file
    }

    override fun attachment(id: String, offset: Long): InputStream {
        val file = attachmentFile(id)
        return try {
            val channel = FileChannel.open(file, StandardOpenOption.READ)
            channel.position(offset.coerceAtLeast(0))
            Channels.newInputStream(channel)
        } catch (e: NoSuchFileException) {
            // Messages in iCloud keeps older attachments only there until they're opened.
            throw failed("That attachment is in iCloud. Open it in Messages on ${pages.words.device} first.", ServiceError.Code.NOT_FOUND, e)
        } catch (e: FileSystemException) {
            throw failed(pages.words.fullDiskAccess(), ServiceError.Code.NEEDS_PERMISSION, e)
        }
    }

    // ---- Reading the database ------------------------------------------------------------------

    /** The conversations newest first, or just the one with [guid]. */
    private fun chats(cursor: Mark?, guid: String?, limit: Int): List<Row> {
        val s = schema()
        val newest = if (s.joinDate) "j.message_date DESC, j.message_id DESC" else "x.date DESC, x.ROWID DESC"
        val where = buildList {
            if (guid != null) add("c.guid = ?")
            if (cursor != null) add("(m.date < ? OR (m.date = ? AND c.ROWID < ?))")
        }
        return query(
            """
            SELECT c.ROWID AS chat, c.guid AS guid, c.style AS style, c.chat_identifier AS identifier,
                   c.service_name AS service, c.display_name AS name,
                   m.date AS date, m.text AS text, m.attributedBody AS body, m.is_from_me AS mine, m.cache_has_attachments AS files
            FROM chat c
            JOIN message m ON m.ROWID = (
                SELECT j.message_id FROM chat_message_join j JOIN message x ON x.ROWID = j.message_id
                WHERE j.chat_id = c.ROWID ${s.shown("x")}
                ORDER BY $newest
                LIMIT 1)
            ${if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")}
            ORDER BY m.date DESC, c.ROWID DESC
            LIMIT ?
            """,
            listOfNotNull(guid) + (cursor?.let { listOf(it.date, it.date, it.row) } ?: emptyList()) + limit,
            decode = listOf("body"),
        )
    }

    private fun conversationsOf(rows: List<Row>): List<Conversation> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.mapNotNull { it.long("chat") }
        val marks = ids.joinToString(",") { "?" }
        val people = query(
            "SELECT j.chat_id AS chat, h.id AS address FROM chat_handle_join j JOIN handle h ON h.ROWID = j.handle_id WHERE j.chat_id IN ($marks) ORDER BY j.chat_id, h.ROWID",
            ids,
        ).groupBy({ it.long("chat") }, { it.text("address") }).mapValues { (_, addresses) -> addresses.filterNotNull().distinct() }
        val unread = query(
            """
            SELECT j.chat_id AS chat, COUNT(*) AS unread FROM chat_message_join j JOIN message m ON m.ROWID = j.message_id
            WHERE j.chat_id IN ($marks) AND m.is_from_me = 0 AND m.is_read = 0 ${schema().shown("m")}
            GROUP BY j.chat_id
            """,
            ids,
        ).associate { it.long("chat") to (it.long("unread") ?: 0) }
        var byChat = 0
        var byContacts = 0
        val unnamed = ArrayList<String>()
        return rows.mapNotNull { row ->
            val chat = row.long("chat") ?: return@mapNotNull null
            val group = row.long("style") == GROUP_STYLE
            val persons = people[chat].orEmpty().map { Person(it, contacts?.nameFor(it)) }
            val identifier = row.text("identifier").orEmpty()
            val title = row.text("name")?.takeIf { it.isNotBlank() }
                ?: persons.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.name ?: it.address }
                ?: contacts?.nameFor(identifier) ?: identifier
            when {
                !row.text("name").isNullOrBlank() -> byChat++
                persons.isNotEmpty() && persons.all { it.name != null } -> byContacts++
                else -> unnamed += persons.filter { it.name == null }.map { it.address }.ifEmpty { listOf(identifier) }
            }
            Conversation(
                id = row.text("guid") ?: return@mapNotNull null,
                title = title,
                people = persons,
                group = group,
                snippet = clean(row.text("text")) ?: clean(row.text("body")) ?: if ((row.long("files") ?: 0) > 0) "Attachment" else null,
                snippetMine = row.long("mine") == 1L,
                last = appleTime(row.long("date") ?: 0),
                unread = (unread[chat] ?: 0).toInt(),
                service = service(row.text("service")),
            )
        }.also { made ->
            if (made.size > 1) pages.note(
                "conversations: ${made.size}, named by the chat $byChat, by Contacts $byContacts, " +
                    "${made.size - byChat - byContacts} with ${unnamed.size} numbers or addresses Contacts has no name for " +
                    "(${contacts?.nearMisses(unnamed) ?: 0} match one there on the last 7 digits)",
            )
        }
    }

    private fun messagesOf(rows: List<Row>): List<Message> {
        if (rows.isEmpty()) return emptyList()
        val withFiles = rows.filter { (it.long("files") ?: 0) > 0 }.mapNotNull { it.long("id") }
        val files = if (withFiles.isEmpty()) emptyMap() else query(
            """
            SELECT j.message_id AS message, a.guid AS guid, a.mime_type AS mime, a.transfer_name AS name, a.total_bytes AS size, a.uti AS uti
            FROM message_attachment_join j JOIN attachment a ON a.ROWID = j.attachment_id
            WHERE j.message_id IN (${withFiles.joinToString(",") { "?" }}) ${if (schema().attachmentHidden) "AND a.hide_attachment = 0" else ""}
            ORDER BY a.ROWID
            """,
            withFiles,
        ).groupBy({ it.long("message") }, { row ->
            val name = row.text("name")
            Attachment(
                id = row.text("guid") ?: "",
                mime = row.text("mime") ?: name?.let(MacFiles::mimeOf) ?: "application/octet-stream",
                name = name,
                size = row.long("size")?.takeIf { it > 0 },
            )
        })
        return rows.mapNotNull { row ->
            val id = row.long("id") ?: return@mapNotNull null
            val text = clean(row.text("text")) ?: clean(row.text("body"))
            val attached = files[id].orEmpty().filter { it.id.isNotEmpty() }
            // What has neither text nor a file (an app's bubble, a message unsent) isn't shown.
            if (text == null && attached.isEmpty()) return@mapNotNull null
            val mine = row.long("mine") == 1L
            Message(
                id = row.text("guid") ?: return@mapNotNull null,
                conversation = row.text("chat") ?: "",
                from = if (mine) null else row.text("address")?.let { Person(it, contacts?.nameFor(it)) },
                text = text,
                at = appleTime(row.long("date") ?: 0),
                attachments = attached,
                delivery = if (mine) delivery(row) else null,
                service = service(row.text("service")),
            )
        }
    }

    /** Starts hearing the database change, the first time another device looks. */
    private fun start() {
        if (watching) return
        synchronized(this) {
            if (watching) return
            if (access() != null) return
            val marks = query("SELECT MAX(ROWID) AS row, MAX(date_delivered) AS delivered, MAX(date_read) AS seen FROM message").firstOrNull()
            lastRow = marks?.long("row") ?: 0
            lastStamp = maxOf(marks?.long("delivered") ?: 0, marks?.long("seen") ?: 0)
            layer.on("file.changed") { heard -> if (heard.str("tag") == TAG) thread(name = "pages-messages", isDaemon = true) { changed() } }
            layer.ask("file.watch") {
                put("tag", TAG)
                putJsonArray("paths") {
                    add(db)
                    add("$db-wal")
                }
            }
            watching = true
        }
    }

    /** What is new since last time, and what of this Mac's own was delivered or read. */
    @Synchronized
    private fun changed() {
        val rows = runCatching {
            query(
                """
                SELECT m.ROWID AS id, $MESSAGE_COLUMNS, c.guid AS chat, m.date_delivered AS deliveredAt
                FROM message m
                JOIN chat_message_join j ON j.message_id = m.ROWID
                JOIN chat c ON c.ROWID = j.chat_id
                LEFT JOIN handle h ON h.ROWID = m.handle_id
                WHERE m.ROWID > ? AND (m.ROWID > ? OR (m.is_from_me = 1 AND (m.date_delivered > ? OR m.date_read > ?))) ${schema().shown("m")}
                ORDER BY m.ROWID
                LIMIT 200
                """,
                listOf(lastRow - RECENT, lastRow, lastStamp, lastStamp),
                decode = listOf("body"),
            )
        }.getOrNull() ?: return
        if (rows.isEmpty()) return
        lastRow = maxOf(lastRow, rows.maxOf { it.long("id") ?: 0 })
        lastStamp = maxOf(lastStamp, rows.maxOf { maxOf(it.long("deliveredAt") ?: 0, it.long("readAt") ?: 0) })
        for (message in messagesOf(rows)) pages.changes.messageChanged(message)
        for (guid in rows.mapNotNull { it.text("chat") }.distinct()) {
            runCatching { conversationsOf(chats(cursor = null, guid = guid, limit = 1)).firstOrNull() }.getOrNull()?.let(pages.changes::conversationChanged)
        }
    }

    /** Copies a file into Messages' own folder to be sent from there. Copies from earlier days are cleared. */
    private fun stage(file: File): File {
        val old = System.currentTimeMillis() - 24 * 3600_000L
        outbox.listFiles().orEmpty().filter { it.lastModified() < old }.forEach { it.deleteRecursively() }
        val folder = File(outbox, UUID.randomUUID().toString()).also { it.mkdirs() }
        return file.copyTo(File(folder, MacFiles.cleanName(file.name)))
    }

    private fun expand(path: String): String = if (path.startsWith("~/")) home + path.substring(1) else path

    private fun schema(): Schema = schema ?: Schema(
        message = columns("message"),
        attachment = columns("attachment"),
        join = columns("chat_message_join"),
    ).also { schema = it }

    private fun columns(table: String): Set<String> = query("SELECT name AS name FROM pragma_table_info(?)", listOf(table)).mapNotNull { it.text("name") }.toSet()

    /** Runs [sql] on the database, read only, through the native layer. */
    private fun query(sql: String, args: List<Any?> = emptyList(), decode: List<String> = emptyList()): List<Row> {
        val answer = layer.ask("sqlite.query", 30) {
            put("path", db)
            put("sql", sql.trimIndent())
            putJsonArray("args") {
                for (arg in args) when (arg) {
                    null -> add(JsonNull)
                    is Number -> add(arg)
                    else -> add(arg.toString())
                }
            }
            putJsonArray("decode") { decode.forEach { add(it) } }
        } ?: throw failed(pages.words.noNative(), ServiceError.Code.BUSY)
        when (answer.error) {
            null -> {}
            "denied" -> throw failed(pages.words.fullDiskAccess(), ServiceError.Code.NEEDS_PERMISSION)
            "missing" -> return emptyList()
            "busy" -> throw failed(pages.words.busy(), ServiceError.Code.BUSY)
            else -> throw failed("The Messages database on ${pages.words.device} can't be read.")
        }
        val names = answer.list("columns").mapIndexed { index, name -> name.text().orEmpty() to index }.toMap()
        return answer.list("rows").mapNotNull { (it as? kotlinx.serialization.json.JsonArray)?.let { values -> Row(names, values) } }
    }

    /** What the database has of the columns that came in later macOS versions. */
    private class Schema(message: Set<String>, attachment: Set<String>, join: Set<String>) {
        private val tapbacks = "associated_message_type" in message
        private val events = "item_type" in message
        private val unsent = "date_retracted" in message
        val attachmentHidden = "hide_attachment" in attachment
        val joinDate = "message_date" in join

        /** Leaves out what isn't a message: tapbacks, a group's renames and joins, what was unsent. */
        fun shown(m: String) = buildString {
            if (tapbacks) append(" AND $m.associated_message_type = 0")
            if (events) append(" AND $m.item_type = 0")
            if (unsent) append(" AND ($m.date_retracted IS NULL OR $m.date_retracted = 0)")
        }
    }

    internal class Row(private val names: Map<String, Int>, private val values: List<JsonElement>) {
        fun text(name: String): String? = names[name]?.let { values.getOrNull(it) }.text()
        fun long(name: String): Long? = names[name]?.let { values.getOrNull(it) }.number()
    }

    /** Where a page of a list ends: a date in Messages' own clock, and the row. */
    private data class Mark(val date: Long, val row: Long) {
        override fun toString() = "$date:$row"

        companion object {
            fun parse(text: String?): Mark? {
                val (date, row) = text?.split(':')?.takeIf { it.size == 2 } ?: return null
                return Mark(date.toLongOrNull() ?: return null, row.toLongOrNull() ?: return null)
            }
        }
    }

    companion object {
        private const val TAG = "messages"
        private const val GROUP_STYLE = 43L
        /** How far back delivery and reading are looked for. */
        private const val RECENT = 500L
        private const val APPLE_EPOCH = 978_307_200_000L

        private val MESSAGE_COLUMNS = """
            m.guid AS guid, m.text AS text, m.attributedBody AS body, m.date AS date, m.is_from_me AS mine,
            h.id AS address, m.service AS service, m.is_delivered AS delivered, m.is_sent AS sent,
            m.date_read AS readAt, m.error AS error, m.cache_has_attachments AS files
        """.trimIndent()

        /** Messages counts time from 2001, in nanoseconds since macOS 10.13 and in seconds before. */
        internal fun appleTime(value: Long): Long = if (value > 100_000_000_000L) value / 1_000_000 + APPLE_EPOCH else value * 1000 + APPLE_EPOCH

        /** The text as written: without the marks that stand for attachments. */
        internal fun clean(text: String?): String? = text?.replace("￼", "")?.trim()?.ifEmpty { null }

        internal fun service(name: String?): Service = when (name) {
            "SMS" -> Service.SMS
            "RCS" -> Service.RCS
            else -> Service.IMESSAGE
        }

        private fun delivery(row: Row): Delivery = when {
            (row.long("error") ?: 0) != 0L -> Delivery.FAILED
            (row.long("readAt") ?: 0) > 0 -> Delivery.READ
            row.long("delivered") == 1L -> Delivery.DELIVERED
            row.long("sent") == 1L -> Delivery.SENT
            else -> Delivery.SENDING
        }
    }
}
