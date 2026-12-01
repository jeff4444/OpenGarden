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

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Attachment
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Delivery
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.MessagesSource
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Person
import dev.opengarden.core.pages.RcsPairing
import dev.opengarden.core.pages.RcsState
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Service
import me.kavishdevar.librepods.LibrePodsApplication
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Texts: the phone's own SMS and MMS store, the one Google Messages keeps too, read with READ_SMS
 * and sent with SEND_SMS. A text sent from here goes out through the phone and Android files it in
 * the store's sent box itself, so Google Messages shows it in the same thread. Chats that use RCS
 * aren't in the store and don't show; RCS is a later piece ([rcs] says it is off).
 *
 * OpenGarden isn't the phone's texting app, and Android lets only that app write to the store,
 * so read state is kept here, per conversation, as "read up to". Sending pictures and group texts
 * (both MMS) isn't built yet; each says so.
 *
 * A conversation's id is the store's thread number. A message's is "s" (SMS) or "m" (MMS) and its
 * number; an attachment's is "p" and the MMS part's number. A message just sent is "pending:…"
 * until Android has filed it, and then is sent again under its own id.
 *
 * The text store is listened to only while another device has its Messages open ([watched]):
 * nobody else would hear what changed. And each device is asked about once before it may send
 * texts from here ([senders]).
 */
class PhoneTexts(private val phone: PhoneSources) : MessagesSource {

    private val context = phone.context
    private val resolver = context.contentResolver
    private val marks = context.getSharedPreferences("pages_texts", Context.MODE_PRIVATE)
    private val questions = TextSenderQuestions(context)

    /** Which devices may send texts from here: asked once each, kept, changed on their pages. */
    internal val senders = TextSenders(
        TextSenderQuestions.Kept(context.getSharedPreferences("pages_text_senders", Context.MODE_PRIVATE)),
        ask = questions::ask,
        unask = questions::cancel,
    )

    fun allowed() = phone.granted(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS)

    override fun readiness(): Pair<Readiness, String?> =
        if (allowed()) Readiness.READY to null
        else Readiness.NEEDS_PERMISSION to "Messages need a permission on ${phone.name()}"

    /**
     * Texts only. RCS_AVAILABLE comes back once turning RCS on (pairing with Google Messages)
     * is built: offering it before put a "Turn on RCS" button on pages that could only fail.
     */
    override fun abilities(): Set<String> = setOf(Abilities.SMS)

    override fun rcs(): RcsPairing = RcsPairing(RcsState.OFF)

    override fun setRcs(on: Boolean) {
        throw ServiceError(ServiceError.Code.NOT_OFFERED, "Turning on RCS isn’t built yet.")
    }

    // ---- Conversations ----

    private class ThreadRow(val id: Long, val date: Long, val recipients: List<Long>, val snippet: String?, val attachment: Boolean)

    /** The latest message of a thread: when, whose, and which. */
    private class Latest(val at: Long, val mine: Boolean, val mms: Long?)

    override fun conversations(cursor: String?, limit: Int): Page<Conversation> {
        phone.need(this)
        val from = cursor?.toIntOrNull() ?: 0
        val rows = threads(null, emptyArray(), from, limit)
        val items = describe(rows)
        return Page(items, next = if (rows.size >= limit) (from + rows.size).toString() else null)
    }

    private fun conversation(thread: Long): Conversation? = describe(threads("_id = ?", arrayOf(thread.toString()), 0, 1)).firstOrNull()

    private fun threads(selection: String?, args: Array<String>, from: Int, limit: Int): List<ThreadRow> {
        val rows = mutableListOf<ThreadRow>()
        val where = listOfNotNull("message_count > 0", selection).joinToString(" AND ")
        val projection = arrayOf("_id", "date", "recipient_ids", "snippet", "has_attachment")
        resolver.query(SIMPLE_THREADS, projection, where, args, "date DESC")?.use { c ->
            if (from > 0 && !c.moveToPosition(from - 1)) return rows
            while (rows.size < limit && c.moveToNext()) {
                val recipients = c.getString(2).orEmpty().split(' ').mapNotNull { it.toLongOrNull() }
                rows += ThreadRow(c.getLong(0), c.getLong(1), recipients, c.getString(3), c.getInt(4) != 0)
            }
        }
        return rows
    }

    private fun describe(rows: List<ThreadRow>): List<Conversation> {
        if (rows.isEmpty()) return emptyList()
        val addresses = canonicalAddresses()
        val ids = rows.joinToString(",") { it.id.toString() }
        val latest = HashMap<Long, Latest>()
        val unread = HashMap<Long, Int>()
        val readUpTo = rows.associate { it.id to marks.getLong(it.id.toString(), 0L) }
        fun saw(thread: Long, at: Long, mine: Boolean, inbox: Boolean, read: Boolean, mms: Long?) {
            val was = latest[thread]
            if (was == null || at > was.at) latest[thread] = Latest(at, mine, mms)
            if (inbox && !read && at > (readUpTo[thread] ?: 0L)) unread[thread] = (unread[thread] ?: 0) + 1
        }
        // Only small columns, for every message of these threads: which is newest, and how many are unread.
        resolver.query(Telephony.Sms.CONTENT_URI, arrayOf("thread_id", "date", "type", "read"), "thread_id IN ($ids) AND type != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}", null, null)?.use { c ->
            while (c.moveToNext()) {
                val inbox = c.getInt(2) == Telephony.Sms.MESSAGE_TYPE_INBOX
                saw(c.getLong(0), c.getLong(1), !inbox, inbox, c.getInt(3) != 0, null)
            }
        }
        resolver.query(Telephony.Mms.CONTENT_URI, arrayOf("thread_id", "date", "msg_box", "read", "_id"), "thread_id IN ($ids) AND $MMS_SHOWN", null, null)?.use { c ->
            while (c.moveToNext()) {
                val inbox = c.getInt(2) == Telephony.Mms.MESSAGE_BOX_INBOX
                saw(c.getLong(0), c.getLong(1) * 1000, !inbox, inbox, c.getInt(3) != 0, c.getLong(4))
            }
        }
        return rows.map { row ->
            val people = row.recipients.mapNotNull { addresses[it] }.map { Person(it, phone.contacts.nameOf(it)) }
            val last = latest[row.id]
            Conversation(
                id = row.id.toString(),
                title = people.joinToString(", ") { it.name ?: it.address }.ifEmpty { "Unknown" },
                people = people,
                group = people.size > 1,
                snippet = last?.mms?.let(::mmsSnippet) ?: row.snippet?.takeIf { it.isNotBlank() } ?: if (row.attachment) "Attachment" else null,
                snippetMine = last?.mine == true,
                last = last?.at ?: row.date,
                unread = unread[row.id] ?: 0,
                service = Service.SMS,
            )
        }.also { made ->
            // Counts only, for when another device shows numbers where names were expected.
            val unnamed = made.flatMap { it.people }.count { it.name == null }
            if (made.size > 1) Log.i(PhoneSources.TAG, "texts: ${made.size} conversation(s), ${made.count { c -> c.people.isNotEmpty() && c.people.all { it.name != null } }} named by Contacts, $unnamed number(s) Contacts has no name for, contacts allowed: ${phone.contacts.allowed()}")
        }
    }

    private fun canonicalAddresses(): Map<Long, String> {
        val all = HashMap<Long, String>()
        resolver.query(CANONICAL_ADDRESSES, arrayOf("_id", "address"), null, null, null)?.use { c ->
            while (c.moveToNext()) c.getString(1)?.let { all[c.getLong(0)] = it }
        }
        return all
    }

    // ---- A thread ----

    override fun thread(conversation: String, before: String?, limit: Int): Page<Message> {
        phone.need(this)
        val thread = conversation.toLongOrNull() ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That conversation isn’t on ${phone.name()} any more.")
        // The cursor is the oldest time on the page before, and the messages at exactly that time already shown.
        val beforeAt = before?.substringBefore('|')?.toLongOrNull()
        val shown = before?.substringAfter('|', "")?.split(',')?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val texts = smsRows("thread_id = ? AND type != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}" + (if (beforeAt != null) " AND date <= ?" else ""),
            listOfNotNull(thread.toString(), beforeAt?.toString()).toTypedArray(), "date DESC", limit + 1, shown)
        val mms = mmsRows("thread_id = ? AND $MMS_SHOWN" + (if (beforeAt != null) " AND date <= ?" else ""),
            listOfNotNull(thread.toString(), beforeAt?.let { Math.floorDiv(it, 1000).toString() }).toTypedArray(), "date DESC", limit + 1, shown)
        val all = (texts + mms).sortedByDescending { it.at }
        val page = all.take(limit)
        val next = if (all.size > limit && page.isNotEmpty()) {
            val oldest = page.last().at
            val atOldest = page.filter { it.at == oldest }.map { it.id } + (if (oldest == beforeAt) shown else emptySet())
            "$oldest|${atOldest.joinToString(",")}"
        } else null
        return Page(page.map { it.copy(conversation = conversation) }, next = next)
    }

    private fun smsRows(selection: String, args: Array<String>, order: String, limit: Int, skip: Set<String> = emptySet()): List<Message> {
        val found = mutableListOf<Message>()
        resolver.query(Telephony.Sms.CONTENT_URI, SMS_COLUMNS, selection, args, order)?.use { c ->
            while (found.size < limit && c.moveToNext()) {
                val id = "s${c.getLong(0)}"
                if (id in skip) continue
                found += sms(id, c.getLong(1), c.getString(2), c.getLong(3), c.getInt(4), c.getString(5), c.getInt(6))
            }
        }
        return found
    }

    private fun sms(id: String, thread: Long, address: String?, date: Long, type: Int, body: String?, status: Int): Message {
        val inbox = type == Telephony.Sms.MESSAGE_TYPE_INBOX
        return Message(
            id = id,
            conversation = thread.toString(),
            from = if (inbox) address?.let { Person(it, phone.contacts.nameOf(it)) } else null,
            text = body,
            at = date,
            delivery = if (inbox) null else when (type) {
                Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> Delivery.SENDING
                Telephony.Sms.MESSAGE_TYPE_FAILED -> Delivery.FAILED
                else -> when (status) {
                    Telephony.Sms.STATUS_COMPLETE -> Delivery.DELIVERED
                    Telephony.Sms.STATUS_FAILED -> Delivery.FAILED
                    else -> Delivery.SENT
                }
            },
            service = Service.SMS,
        )
    }

    private fun mmsRows(selection: String, args: Array<String>, order: String, limit: Int, skip: Set<String> = emptySet()): List<Message> {
        val found = mutableListOf<Message>()
        resolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "thread_id", "date", "msg_box"), selection, args, order)?.use { c ->
            while (found.size < limit && c.moveToNext()) {
                val number = c.getLong(0)
                val id = "m$number"
                if (id in skip) continue
                found += mms(number, c.getLong(1), c.getLong(2) * 1000, c.getInt(3))
            }
        }
        return found
    }

    private class Part(val id: Long, val mime: String, val text: String?, val name: String?)

    private fun parts(mms: Long): List<Part> {
        val parts = mutableListOf<Part>()
        resolver.query(Uri.parse("content://mms/$mms/part"), arrayOf("_id", "ct", "text", "name", "cl"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(1)?.lowercase() ?: continue
                parts += Part(c.getLong(0), mime, c.getString(2), c.getString(3) ?: c.getString(4))
            }
        }
        return parts
    }

    private fun mms(number: Long, thread: Long, at: Long, box: Int): Message {
        val inbox = box == Telephony.Mms.MESSAGE_BOX_INBOX
        val parts = parts(number)
        val text = parts.filter { it.mime == "text/plain" }.mapNotNull { it.text }.joinToString("\n").ifEmpty { null }
        val from = if (!inbox) null else {
            resolver.query(Uri.parse("content://mms/$number/addr"), arrayOf("address"), "type = $PDU_FROM", null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }?.let { Person(it, phone.contacts.nameOf(it)) }
        }
        return Message(
            id = "m$number",
            conversation = thread.toString(),
            from = from,
            text = text,
            at = at,
            attachments = parts.filter { it.mime != "text/plain" && it.mime != "application/smil" }.map { Attachment("p${it.id}", it.mime, it.name) },
            delivery = if (inbox) null else when (box) {
                Telephony.Mms.MESSAGE_BOX_OUTBOX -> Delivery.SENDING
                Telephony.Mms.MESSAGE_BOX_FAILED -> Delivery.FAILED
                else -> Delivery.SENT
            },
            service = Service.SMS,
        )
    }

    /** What a conversation list says of an MMS: its text, else what it carries. */
    private fun mmsSnippet(mms: Long): String {
        val parts = parts(mms)
        parts.firstOrNull { it.mime == "text/plain" && !it.text.isNullOrBlank() }?.let { return it.text!!.take(200) }
        return when {
            parts.any { it.mime.startsWith("image/") } -> "Photo"
            parts.any { it.mime.startsWith("video/") } -> "Video"
            parts.any { it.mime.startsWith("audio/") } -> "Audio"
            else -> "Message"
        }
    }

    override fun attachment(id: String, offset: Long): InputStream {
        phone.need(this)
        val number = id.removePrefix("p").toLongOrNull() ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That attachment isn’t on ${phone.name()} any more.")
        val file = runCatching { resolver.openFileDescriptor(Uri.parse("content://mms/part/$number"), "r") }.getOrNull()
            ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That attachment isn’t on ${phone.name()} any more.")
        val stream = ParcelFileDescriptor.AutoCloseInputStream(file)
        if (offset > 0) stream.channel.position(offset)
        return phone.locks.holding(stream)
    }

    /** A picture sent in an MMS, made small here so only that crosses Wi-Fi. Null for anything else. */
    override fun attachmentThumbnail(id: String, size: Int): ByteArray? {
        phone.need(this)
        val number = id.removePrefix("p").toLongOrNull() ?: return null
        val uri = Uri.parse("content://mms/part/$number")
        val mime = resolver.query(uri, arrayOf("ct"), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        if (mime?.startsWith("image/") != true) return null
        return phone.thumbnail {
            runCatching {
                // Decoded at about the size asked for, never in full.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            }.getOrNull()?.fit(size)?.jpeg()
        }
    }

    override fun markRead(conversation: String) {
        phone.need(this)
        val thread = conversation.toLongOrNull() ?: return
        marks.edit().putLong(thread.toString(), System.currentTimeMillis()).apply()
        conversation(thread)?.let(phone.out::conversationChanged)
    }

    // ---- Sending ----

    private class Pending(val thread: Long?, val text: String, val at: Long)

    private val pending = ConcurrentHashMap<String, Pending>()

    /** As [send], once [device] may: the first time, the person here is asked, and the text waits for the answer. */
    override fun sendFor(device: String, name: String, conversation: String?, to: List<String>, text: String?, attachments: List<File>): Message {
        phone.need(this)
        senders.check(device, name, phone.name())
        return send(conversation, to, text, attachments)
    }

    override fun send(conversation: String?, to: List<String>, text: String?, attachments: List<File>): Message {
        phone.need(this)
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING)) {
            throw ServiceError(ServiceError.Code.NOT_OFFERED, "${phone.name()} can’t send texts.")
        }
        if (attachments.isNotEmpty()) throw ServiceError(ServiceError.Code.NOT_OFFERED, "Pictures can’t be sent in texts from here yet. Send it on ${phone.name()}.")
        val words = text?.takeIf { it.isNotBlank() } ?: throw ServiceError(ServiceError.Code.FAILED, "There’s nothing to send.")
        val recipients = if (conversation != null) {
            val thread = conversation.toLongOrNull()?.let(::conversation)
                ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That conversation isn’t on ${phone.name()} any more.")
            thread.people.map { it.address }
        } else to.filter { it.isNotBlank() }
        if (recipients.isEmpty()) throw ServiceError(ServiceError.Code.FAILED, "Who is it to?")
        if (recipients.size > 1) throw ServiceError(ServiceError.Code.NOT_OFFERED, "Group texts can’t be sent from here yet. Send it on ${phone.name()}.")
        val address = recipients.single()
        // A thread the store already has; a new one is made only by the texting app, when Android files this text.
        val thread = conversation?.toLongOrNull() ?: runCatching { Telephony.Threads.getOrCreateThreadId(context, address) }.getOrNull()

        val sms = context.getSystemService(SmsManager::class.java)
        val parts = sms.divideMessage(words)
        val token = UUID.randomUUID().toString()
        // Android puts where it filed the text into the last part's "sent" intent; it must be mutable to take it.
        val sent = ArrayList(parts.indices.map { index ->
            if (index != parts.lastIndex) null
            else PendingIntent.getBroadcast(
                context,
                token.hashCode(),
                Intent(context, TextSentReceiver::class.java).putExtra(TOKEN, token),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
        })
        pending[token] = Pending(thread, words, System.currentTimeMillis())
        try {
            sms.sendMultipartTextMessage(address, null, parts, sent, null)
        } catch (e: Exception) {
            pending.remove(token)
            throw ServiceError(ServiceError.Code.FAILED, "${phone.name()} couldn’t send it.", e)
        }
        Log.i(PhoneSources.TAG, "texts: sending, ${parts.size} part(s)")
        // To a new number, the conversation is known once Android has filed it (the change that follows says).
        return Message(id = "pending:$token", conversation = thread?.toString().orEmpty(), text = words, at = System.currentTimeMillis(), delivery = Delivery.SENDING, service = Service.SMS)
    }

    /** The text with [token] went, or didn't. [filed] is where Android filed it, when it says. */
    internal fun sent(token: String, ok: Boolean, filed: String?) {
        val was = pending.remove(token) ?: return
        phone.worker.post {
            val stored = filed?.let(Uri::parse)?.lastPathSegment?.toLongOrNull()
                ?.let { smsRows("_id = ?", arrayOf(it.toString()), "_id DESC", 1).firstOrNull() }
            if (stored != null) {
                unsettled[stored.id] = stored.delivery
                phone.out.messageChanged(stored)
            } else {
                phone.out.messageChanged(Message(id = "pending:$token", conversation = was.thread?.toString().orEmpty(), text = was.text, at = was.at, delivery = if (ok) Delivery.SENT else Delivery.FAILED))
            }
            (stored?.conversation?.toLongOrNull() ?: was.thread)?.let(::conversation)?.let(phone.out::conversationChanged)
            Log.i(PhoneSources.TAG, "texts: ${if (ok) "sent" else "not sent"}${if (stored != null) ", filed" else ""}")
        }
    }

    // ---- Hearing new texts ----

    private var observer: ContentObserver? = null
    @Volatile private var lastSms = 0L
    @Volatile private var lastMms = 0L

    /** The person's own texts not yet delivered, to say when they are. Their ids, and how they stood. */
    private val unsettled = ConcurrentHashMap<String, Delivery?>()

    private val look = Runnable { news() }

    /** Another device has this phone's Messages open now: only then is the store listened to. */
    @Volatile private var watched = false

    override fun watched(watched: Boolean) {
        this.watched = watched
        listen()
    }

    /**
     * Listens to the text store while texts are allowed and a device watches them, and stops
     * otherwise: every new text is read only for a page that shows it.
     */
    internal fun listen() {
        phone.worker.post {
            val want = watched && allowed()
            val now = observer
            if (!want) {
                if (now != null) {
                    resolver.unregisterContentObserver(now)
                    observer = null
                    phone.worker.removeCallbacks(look)
                    Log.i(PhoneSources.TAG, "texts: stopped listening")
                }
                return@post
            }
            if (now != null) return@post
            lastSms = maxId(Telephony.Sms.CONTENT_URI)
            lastMms = maxId(Telephony.Mms.CONTENT_URI)
            observer = object : ContentObserver(phone.worker) {
                override fun onChange(selfChange: Boolean) {
                    phone.worker.removeCallbacks(look)
                    phone.worker.postDelayed(look, 800)
                }
            }.also {
                resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, it)
                resolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, it)
                resolver.registerContentObserver(Telephony.MmsSms.CONTENT_URI, true, it)
            }
            Log.i(PhoneSources.TAG, "texts: listening, a device watches")
        }
    }

    private fun maxId(uri: Uri): Long =
        resolver.query(uri, arrayOf("_id"), null, null, "_id DESC")?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L

    private fun news() {
        if (!allowed()) return
        val threads = HashSet<Long>()
        val started = SystemClock.elapsedRealtime()
        smsRows("_id > ? AND type != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}", arrayOf(lastSms.toString()), "_id ASC", NEWS_AT_MOST).forEach { message ->
            message.id.removePrefix("s").toLongOrNull()?.let { if (it > lastSms) lastSms = it }
            if (message.from == null) unsettled[message.id] = message.delivery
            threads += message.conversation.toLong()
            phone.out.messageChanged(message)
        }
        mmsRows("_id > ? AND $MMS_SHOWN", arrayOf(lastMms.toString()), "_id ASC", NEWS_AT_MOST).forEach { message ->
            message.id.removePrefix("m").toLongOrNull()?.let { if (it > lastMms) lastMms = it }
            threads += message.conversation.toLong()
            phone.out.messageChanged(message)
        }
        // The person's own texts on their way: sent, delivered or failed since.
        for ((id, was) in unsettled.entries.toList()) {
            val now = smsRows("_id = ?", arrayOf(id.removePrefix("s")), "_id DESC", 1).firstOrNull()
            if (now == null || now.delivery == Delivery.DELIVERED || now.delivery == Delivery.FAILED || System.currentTimeMillis() - now.at > SETTLED_MS) unsettled.remove(id)
            else unsettled[id] = now.delivery
            if (now != null && now.delivery != was) {
                threads += now.conversation.toLong()
                phone.out.messageChanged(now)
            }
        }
        threads.forEach { thread -> conversation(thread)?.let(phone.out::conversationChanged) }
        if (threads.isNotEmpty()) Log.i(PhoneSources.TAG, "texts: ${threads.size} conversation(s) changed, looked in ${SystemClock.elapsedRealtime() - started} ms")
    }

    private companion object {
        val SIMPLE_THREADS: Uri = Telephony.Threads.CONTENT_URI.buildUpon().appendQueryParameter("simple", "true").build()
        val CANONICAL_ADDRESSES: Uri = Uri.parse("content://mms-sms/canonical-addresses")
        val SMS_COLUMNS = arrayOf("_id", "thread_id", "address", "date", "type", "body", "status")
        /** MMS that are messages: sent (128) and received (132), not delivery reports or ones not downloaded yet. */
        const val MMS_SHOWN = "m_type IN (128, 132)"
        /** The address of whoever sent an MMS. */
        const val PDU_FROM = 137
        const val NEWS_AT_MOST = 200
        /** A text not delivered after this long is left as it stands. */
        const val SETTLED_MS = 30 * 60_000L
        const val TOKEN = "token"
    }
}

/** Hears whether a text sent from another device went. */
class TextSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("token") ?: return
        (context.applicationContext as LibrePodsApplication).garden.pages.messages.sent(token, resultCode == Activity.RESULT_OK, intent.getStringExtra("uri"))
    }
}
