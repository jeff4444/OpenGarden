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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.Qr
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Delivery
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.RcsState
import dev.opengarden.core.pages.Service
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch

/** The services a device's Messages carry, from its abilities. */
private val DevicePageModel.services: Set<Service>
    get() = buildSet {
        if (can(Category.MESSAGES, Abilities.SMS)) add(Service.SMS)
        if (can(Category.MESSAGES, Abilities.RCS)) add(Service.RCS)
        if (can(Category.MESSAGES, Abilities.IMESSAGE)) add(Service.IMESSAGE)
        if (isEmpty()) add(Service.SMS)
    }

/** The service a new message goes by. */
private val DevicePageModel.sendsBy: Service
    get() = when {
        Service.IMESSAGE in services -> Service.IMESSAGE
        Service.RCS in services -> Service.RCS
        else -> Service.SMS
    }

/**
 * A device's Messages: its conversations, and the open one beside them on a computer. A phone
 * shows the list here and the conversation on a screen of its own ([ConversationScreen]).
 */
@Composable
internal fun MessagesTab(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    Gate(model, Category.MESSAGES, compact) {
        Watching(model, Category.MESSAGES)
        if (nav.pairing) {
            RcsPairingView(model, nav, compact)
            return@Gate
        }
        if (compact) {
            Conversations(model, nav, compact = true, modifier = Modifier.fillMaxSize())
        } else {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Conversations(model, nav, compact = false, modifier = Modifier.width(290.dp).fillMaxHeight())
                // With none chosen, the newest is open.
                val items = model.messages.conversations.items
                val open = nav.conversation ?: items.firstOrNull()?.id
                val conversation = items.firstOrNull { it.id == open }
                Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(24.dp)).background(look.colors.card)) {
                    when {
                        open == NEW -> NewConversation(model, nav, compact = false)
                        conversation != null -> Thread(model, conversation, compact = false)
                        else -> Empty("Choose a conversation", Modifier.align(Alignment.Center))
                    }
                }
            }
        }
    }
}

/** [PageNavigation.conversation] while a new conversation is being started. */
internal const val NEW = "\u0000new"

@Composable
private fun Conversations(model: DevicePageModel, nav: PageNavigation, compact: Boolean, modifier: Modifier) {
    val messages = model.messages
    val list = messages.conversations
    val query = messages.query.trim()
    val shown = if (query.isEmpty()) list.items else list.items.filter { it.title.contains(query, ignoreCase = true) || it.snippet?.contains(query, ignoreCase = true) == true }
    Column(
        modifier.then(if (compact) Modifier else Modifier.clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(start = 10.dp, end = 10.dp, top = 16.dp, bottom = 10.dp)),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!compact) {
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say("Messages", look.type.name, Modifier.semantics { heading() })
                    Say(PageWords.messagesOn(model.services, model.name), look.type.tiny, color = look.colors.quiet, lines = 1)
                }
                RoundIcon(Icons.Write, "New conversation", { nav.conversation = NEW }, size = 36.dp, color = look.colors.well)
            }
            TypeBox(messages.query, { messages.query = it }, "Search conversations", Modifier.padding(horizontal = 6.dp).fillMaxWidth(), icon = Icons.Search, height = 38.dp)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TypeBox(messages.query, { messages.query = it }, "Search conversations", Modifier.weight(1f), icon = Icons.Search, color = look.colors.card, height = 40.dp)
                RoundIcon(Icons.Write, "New conversation", { nav.conversation = NEW })
            }
        }
        RcsCard(model, nav, Modifier.padding(horizontal = if (compact) 0.dp else 6.dp))
        if (!model.device.here) AwayCard(model.name, PageWords.awayTab(Category.MESSAGES, null))
        when (val state = list.state) {
            Load.Loading -> Fetching(PageWords.getting(Category.MESSAGES, model.name))
            is Load.Failed -> if (state.away) Empty("Messages show when ${model.name} is back.") else Trouble(state.words, list::reload)
            is Load.Ready -> if (shown.isEmpty()) Empty(if (query.isEmpty()) "No conversations on ${model.name} yet." else "No conversation matches “$query”.")
            else LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false).then(if (compact) Modifier.clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(6.dp) else Modifier),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(shown, key = { it.id }) { conversation ->
                    ConversationRow(conversation, chosen = !compact && (nav.conversation ?: list.items.firstOrNull()?.id) == conversation.id) {
                        nav.conversation = conversation.id
                    }
                    if (conversation == shown.last() && list.hasMore && query.isEmpty()) LaunchedEffect(list.items.size) { list.loadMore() }
                }
            }
        }
    }
}

/** What Messages leaves out while RCS is off, and the way to turn it on; or that it stopped. */
@Composable
private fun RcsCard(model: DevicePageModel, nav: PageNavigation, modifier: Modifier) {
    val state = model.rcsState ?: return
    if (model.rcsJustOn) {
        Banner("RCS is on", "Chats that use RCS show here now.", modifier)
        return
    }
    val (words, button) = when (state) {
        RcsState.OFF -> "Showing texts. Chats that use RCS show here once RCS is on." to "Turn on RCS"
        RcsState.LOST -> "RCS stopped on ${model.name}, so this shows texts. Chats that use RCS come back once it’s paired again." to "Pair again"
        RcsState.PAIRING -> "RCS is waiting to be paired with Google Messages on ${model.name}." to "Show the code"
        RcsState.ON -> return
    }
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(look.colors.well).padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Say(words, look.type.small)
        Pressable({ nav.pairing = true }, RoundedCornerShape(17.dp), look.colors.card, Modifier.height(34.dp)) {
            Say(button, look.type.small.copy(fontWeight = FontWeight.SemiBold), Modifier.padding(horizontal = 14.dp), color = look.colors.onTint)
        }
    }
}

@Composable
private fun ConversationRow(conversation: Conversation, chosen: Boolean, onClick: () -> Unit) {
    val unread = conversation.unread > 0
    Pressable(
        onClick,
        RoundedCornerShape(16.dp),
        if (chosen) look.colors.tint else Color.Transparent,
        Modifier.fillMaxWidth().heightIn(min = 64.dp),
        gives = false,
        align = Alignment.CenterStart,
        says = conversation.title + if (unread) ", ${conversation.unread} unread" else "",
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Face(conversation.title, 40.dp, group = conversation.group)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Say(conversation.title, look.type.item.copy(fontWeight = if (unread) FontWeight.Bold else FontWeight.SemiBold), Modifier.weight(1f), lines = 1)
                    if (conversation.last > 0) Say(
                        PageWords.last(conversation.last),
                        look.type.tiny.copy(fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal),
                        color = if (unread) look.colors.accent else look.colors.quiet,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val snippet = (if (conversation.snippetMine) "You: " else "") + (conversation.snippet ?: "")
                    Say(snippet, look.type.small.copy(fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal), Modifier.weight(1f), color = if (unread) look.colors.text else look.colors.quiet, lines = 1)
                    if (unread) CountBadge(conversation.unread, strong = true, small = true)
                }
            }
        }
    }
}

/** One conversation: its header naming who sends it, the messages, and the box that names the service. */
@Composable
internal fun Thread(model: DevicePageModel, conversation: Conversation, compact: Boolean, header: Boolean = !compact) {
    val messages = model.messages
    val thread = messages.thread(conversation.id)
    LaunchedEffect(conversation.id) { messages.markRead(conversation.id) }
    Column(Modifier.fillMaxSize()) {
        if (header) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Face(conversation.title, 36.dp, group = conversation.group)
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Say(conversation.title, look.type.bodyStrong, Modifier.semantics { heading() }, lines = 1)
                    Say(PageWords.thread(conversation.service, model.name), look.type.tiny, color = look.colors.quiet, lines = 1)
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(look.colors.hairline))
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val widest = maxWidth * (if (compact) 0.78f else 0.62f)
            when (val state = thread.state) {
                Load.Loading -> Fetching(PageWords.getting(Category.MESSAGES, model.name), Modifier.align(Alignment.Center))
                is Load.Failed -> Box(Modifier.align(Alignment.Center).padding(20.dp)) {
                    if (state.away) Empty("This conversation shows when ${model.name} is back.") else Trouble(state.words, thread::reload)
                }
                is Load.Ready -> Bubbles(model, conversation, thread, widest, compact)
            }
        }
        Composer(model, conversation, compact)
    }
}

@Composable
private fun Bubbles(model: DevicePageModel, conversation: Conversation, thread: Paged<Message>, widest: Dp, compact: Boolean) {
    // Newest first, drawn from the bottom up.
    val items = thread.items
    LazyColumn(
        Modifier.fillMaxSize(),
        reverseLayout = true,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = if (compact) 14.dp else 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
    ) {
        items(items.size, key = { items[it].id }) { index ->
            val message = items[index]
            val newer = items.getOrNull(index - 1)
            val older = items.getOrNull(index + 1)
            val mine = message.from == null
            // A time under the last of a run: the next is someone else's, or a while later.
            val endsRun = newer == null || (newer.from == null) != mine || newer.from?.address != message.from?.address || newer.at - message.at > 10 * 60_000
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                if (older == null || !PageWords.sameDay(older.at, message.at)) {
                    Say(
                        PageWords.day(message.at) + if (compact) " " + PageWords.clock(message.at) else "",
                        look.type.tinyLabel,
                        Modifier.fillMaxWidth().padding(bottom = 6.dp, top = if (older == null) 0.dp else 8.dp),
                        color = look.colors.quiet,
                        align = TextAlign.Center,
                    )
                }
                if (!mine && conversation.group && (older == null || older.from?.address != message.from?.address)) {
                    Say(message.from?.name ?: message.from?.address ?: "", look.type.tiny, Modifier.padding(start = 6.dp, bottom = 2.dp), color = look.colors.quiet)
                }
                Bubble(model, message, mine, widest, compact)
                if (endsRun) {
                    val under = if (mine && newer == null) delivered(message) else PageWords.clock(message.at)
                    if (under != null) Say(
                        under,
                        look.type.tiny.copy(fontSize = look.type.badge.fontSize),
                        Modifier.padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = if (newer == null) 0.dp else 2.dp),
                        color = if (message.delivery == Delivery.FAILED) look.colors.danger else look.colors.quiet,
                    )
                }
            }
            if (index == items.lastIndex && thread.hasMore) LaunchedEffect(items.size) { thread.loadMore() }
        }
    }
}

private fun delivered(message: Message): String? = when (message.delivery) {
    Delivery.SENDING -> "Sending…"
    Delivery.SENT -> "Sent"
    Delivery.DELIVERED -> "Delivered"
    Delivery.READ -> "Read ${PageWords.clock(message.at)}"
    Delivery.FAILED -> "Not sent"
    null -> PageWords.clock(message.at)
}

@Composable
private fun Bubble(model: DevicePageModel, message: Message, mine: Boolean, widest: Dp, compact: Boolean) {
    val shape = if (mine) RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp) else RoundedCornerShape(18.dp, 18.dp, 18.dp, 6.dp)
    for (attachment in message.attachments) {
        if (attachment.mime.startsWith("image/") || attachment.mime.startsWith("video/")) {
            val picture = rememberPicture("${model.id}/attachment/${attachment.id}") { model.pages.attachmentThumbnail(model.id, attachment, 480) }
            val width = if (compact) 200.dp else 240.dp
            val ratio = if ((attachment.width ?: 0) > 0 && (attachment.height ?: 0) > 0) attachment.height!!.toFloat() / attachment.width!! else 0.7f
            PictureBox(
                picture,
                softColour(attachment.id),
                shape,
                Modifier.padding(bottom = 4.dp).size(width, (width * ratio).coerceIn(100.dp, 280.dp)).semantics { contentDescription = if (mine) "Photo you sent" else "Photo" },
            )
        } else {
            Row(
                Modifier.padding(bottom = 4.dp).widthIn(max = widest).clip(shape).background(if (mine) look.colors.accent else look.colors.well).padding(horizontal = 14.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.File, if (mine) look.colors.onAccent else look.colors.text, 16.dp)
                Say(attachment.name ?: "Attachment", look.type.bubble, color = if (mine) look.colors.onAccent else look.colors.text, lines = 1)
            }
        }
    }
    val text = message.text
    if (!text.isNullOrEmpty()) {
        Say(
            text,
            if (compact) look.type.body.copy(lineHeight = look.type.point.lineHeight) else look.type.bubble,
            Modifier.widthIn(max = widest).clip(shape).background(if (mine) look.colors.accent else look.colors.well).padding(horizontal = 14.dp, vertical = 9.dp),
            color = if (mine) look.colors.onAccent else look.colors.text,
        )
    }
}

/** The box to type in, naming the service, with a way to add a photo or file. */
@Composable
private fun Composer(model: DevicePageModel, conversation: Conversation, compact: Boolean) {
    val host = LocalPageHost.current
    val messages = model.messages
    val typed = messages.drafts[conversation.id] ?: ""
    val size = if (compact) 44.dp else 40.dp
    val ground = if (compact) look.colors.card else look.colors.well
    Row(
        Modifier.fillMaxWidth().padding(start = if (compact) 12.dp else 16.dp, end = if (compact) 12.dp else 16.dp, top = 12.dp, bottom = if (compact) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (host?.canPick == true) RoundIcon(Icons.Plus, "Add a photo or file", { host.pick { files -> messages.send(conversation, typed, files) } }, size = size, color = ground)
        TypeBox(
            typed,
            { messages.drafts[conversation.id] = it },
            PageWords.box(conversation.service),
            Modifier.weight(1f),
            color = ground,
            height = size,
            style = if (compact) look.type.body else look.type.item.copy(fontWeight = FontWeight.Normal),
            onDone = { messages.send(conversation, typed) },
        )
        RoundIcon(Icons.Up, "Send", { messages.send(conversation, typed) }, size = size, color = look.colors.accent, tint = look.colors.onAccent, enabled = typed.isNotBlank())
    }
}

/** A new conversation: who it is to, then the first message. */
@Composable
internal fun NewConversation(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var to by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val service = model.sendsBy
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!compact) Say("New message", look.type.bodyStrong, Modifier.semantics { heading() })
            TypeBox(to, { to = it }, "To: a name, number or address", Modifier.fillMaxWidth(), color = if (compact) look.colors.card else look.colors.well)
            Say(PageWords.thread(service, model.name), look.type.tiny, color = look.colors.quiet)
            problem?.let { Say(it, look.type.small, color = look.colors.danger) }
        }
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TypeBox(text, { text = it }, PageWords.box(service), Modifier.weight(1f), color = if (compact) look.colors.card else look.colors.well)
            RoundIcon(Icons.Up, "Send", {
                scope.launch {
                    runCatching { model.pages.send(model.id, null, listOf(to.trim()), text).await() }
                        .onSuccess { sent ->
                            model.messages.conversations.reload()
                            nav.conversation = sent.conversation
                        }
                        .onFailure { problem = failure(it, model.name).words }
                }
            }, color = look.colors.accent, tint = look.colors.onAccent, enabled = to.isNotBlank() && text.isNotBlank())
        }
    }
}

/**
 * A conversation on a phone, on a screen of its own: back to the list, who it is with and
 * which device sends it, the messages in a card, and the box to type in.
 */
@Composable
fun ConversationScreen(model: DevicePageModel, nav: PageNavigation) {
    val id = nav.conversation ?: return
    Ground {
        if (id == NEW) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RoundButton(Icons.Back, "Back to messages", { nav.conversation = null })
                Say("New message", look.type.topName, Modifier.semantics { heading() })
            }
            Box(Modifier.weight(1f)) { NewConversation(model, nav, compact = true) }
            return@Ground
        }
        val conversation = model.messages.conversations.items.firstOrNull { it.id == id }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundButton(Icons.Back, "Back to messages", { nav.conversation = null })
            if (conversation != null) {
                Face(conversation.title, 40.dp, group = conversation.group)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Say(conversation.title, look.type.topName, Modifier.semantics { heading() }, lines = 1)
                    Say(PageWords.thread(conversation.service, model.name), look.type.tiny, color = look.colors.quiet, lines = 1)
                }
            }
        }
        if (conversation == null) {
            Fetching(PageWords.getting(Category.MESSAGES, model.name))
            return@Ground
        }
        val thread = model.messages.thread(conversation.id)
        LaunchedEffect(conversation.id) { model.messages.markRead(conversation.id) }
        BoxWithConstraints(Modifier.weight(1f).padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card)) {
            val widest = maxWidth * 0.78f
            when (val state = thread.state) {
                Load.Loading -> Fetching(PageWords.getting(Category.MESSAGES, model.name), Modifier.align(Alignment.Center))
                is Load.Failed -> Box(Modifier.align(Alignment.Center).padding(20.dp)) {
                    if (state.away) Empty("This conversation shows when ${model.name} is back.") else Trouble(state.words, thread::reload)
                }
                is Load.Ready -> Bubbles(model, conversation, thread, widest, compact = true)
            }
        }
        Composer(model, conversation, compact = true)
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * Turning on RCS: the phone starts a Messages for web session, and its code shows here for
 * Google Messages on that phone to scan. Said first: what it gives, and what it talks to.
 */
@Composable
internal fun RcsPairingView(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(model.id) {
        if (model.rcs?.state != RcsState.PAIRING || model.rcs?.code == null) {
            model.messages.setRcs(true) { result ->
                when (result) {
                    is Load.Ready -> result.value?.let { model.rcs = it }
                    is Load.Failed -> problem = result.words
                    Load.Loading -> {}
                }
            }
        }
    }
    // Paired: back to Messages, which says so.
    if (model.rcs?.state == RcsState.ON) {
        LaunchedEffect(Unit) { nav.pairing = false }
    }
    val name = model.name
    val steps: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Step(1, "On $name, open ", "Google Messages")
            Step(2, "Tap your profile picture, then ", "Device pairing", ", then ", "QR code scanner")
            Step(3, if (compact) "Point the phone at the code above" else "Point the phone at the code on the right")
        }
    }
    val note: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(look.colors.well).padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Globe, look.colors.quiet, 20.dp)
            Say(
                "With RCS on, $name reaches Google Messages through Google’s Messages for web service, as a browser would. Your messages stay encrypted between the two. Texts work without it.",
                look.type.small,
            )
        }
    }
    val code: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            val text = model.rcs?.code?.takeIf { model.rcs?.state == RcsState.PAIRING }
            val qr = remember(text) { text?.let { runCatching { Qr.encode(it) }.getOrNull() } }
            if (qr != null) {
                QrPicture(qr, box = if (compact) 240.dp else 270.dp, code = if (compact) 200.dp else 226.dp, mark = false)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(look.colors.accent))
                    Say("Waiting for $name", look.type.bodyStrong)
                }
                Say("The code renews itself every few minutes while this is open.", look.type.small, Modifier.widthIn(max = 270.dp), color = look.colors.quiet, align = TextAlign.Center)
            } else {
                Box(Modifier.size(if (compact) 240.dp else 270.dp).clip(RoundedCornerShape(24.dp)).background(look.colors.well), contentAlignment = Alignment.Center) {
                    Say(problem ?: "Getting a code from $name", look.type.note, Modifier.padding(24.dp), color = if (problem != null) look.colors.text else look.colors.quiet, align = TextAlign.Center)
                }
            }
        }
    }
    val notNow = {
        nav.pairing = false
        if (model.rcs?.state == RcsState.PAIRING) model.messages.setRcs(false) { result -> (result as? Load.Ready)?.value?.let { model.rcs = it } }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (!compact) {
            PaneHead("Turn on RCS", "For Google Messages on $name") {
                SmallButton("Not now", notNow, color = look.colors.card)
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(look.colors.card).padding(36.dp),
                horizontalArrangement = Arrangement.spacedBy(40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Say("Pair Google Messages once", look.type.cardHeading, Modifier.semantics { heading() })
                        Say("Then every device in your garden gets RCS chats and their history from $name, with no pairing of its own.", look.type.body.copy(lineHeight = look.type.lead.lineHeight), color = look.colors.quiet)
                    }
                    steps()
                    note()
                }
                Box(Modifier.width(290.dp), contentAlignment = Alignment.Center) { code() }
            }
        } else {
            Card {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Say("Pair Google Messages once", look.type.askHeading, Modifier.semantics { heading() })
                        Say("Then every device in your garden gets RCS chats and their history from $name, with no pairing of its own.", look.type.note, color = look.colors.quiet)
                    }
                    code()
                    Box(Modifier.fillMaxWidth()) { steps() }
                    note()
                }
            }
            PlainButton("Not now", notNow)
        }
    }
}

/** One numbered thing to do. Every second piece of [words] is said strongly. */
@Composable
private fun Step(number: Int, vararg words: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
        StepNumber(number, strong = true)
        BasicText(
            buildAnnotatedString {
                words.forEachIndexed { index, word ->
                    if (index % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(word) } else append(word)
                }
            },
            Modifier.padding(top = 4.dp),
            style = look.type.body.copy(color = look.colors.text),
        )
    }
}
