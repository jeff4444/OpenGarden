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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** The ground every screen stands on, kept clear of the status bar, the cut-out and the gesture bar. */
@Composable
internal fun Ground(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().background(look.colors.ground).windowInsetsPadding(WindowInsets.safeDrawing), content = content)
}

/** The first thing a new device shows: what OpenGarden is, and the two ways in. */
@Composable
fun WelcomeScreen(onStart: () -> Unit, onJoin: () -> Unit) {
    Ground {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 28.dp, end = 28.dp, top = 64.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            Icon(Icons.Mark, look.colors.accent, 68.dp, Modifier.offset(x = (-8).dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Say("All your devices, one garden.", look.type.hero, Modifier.semantics { heading() })
                Say("Your phones, computers and earbuds, working together. No account.", look.type.lead, color = look.colors.quiet)
            }
            Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Point(Icons.Earbuds, "Earbuds that move to the device you’re using")
                Point(Icons.Clipboard, "Copy on one device, paste on another")
                Point(Icons.Lock, "Private: your devices talk only to each other")
            }
        }
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            MainButton("Start a garden", onStart)
            PlainButton("Join one I already have", onJoin)
        }
    }
}

@Composable
private fun Point(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(look.colors.card), contentAlignment = Alignment.Center) {
            Icon(icon, look.colors.accent, 24.dp)
        }
        Say(text, look.type.point, Modifier.weight(1f))
    }
}

/** Everything in the garden, as the home screen shows it. */
data class GardenView(
    /** One line under the title: how many devices, and whether they're all in reach. */
    val summary: String,
    val earbuds: List<DeviceLine>,
    val others: List<DeviceLine>,
)

/** Home: every device you own, at a glance. */
@Composable
fun GardenScreen(view: GardenView, onSettings: () -> Unit, onDevice: (String) -> Unit, onAdd: () -> Unit) {
    Ground {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Mark, look.colors.accent, 30.dp)
                        Say("OpenGarden", look.type.brand)
                    }
                    RoundButton(Icons.Settings, "Settings", onSettings)
                }
                Say("Your garden", look.type.title, Modifier.padding(top = 14.dp).semantics { heading() })
                Say(view.summary, look.type.body, color = look.colors.quiet)
            }
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
                Section("Earbuds") {
                    if (view.earbuds.isEmpty()) {
                        Say(
                            "None yet. Pair earbuds with this phone in Bluetooth settings and they appear here.",
                            look.type.note,
                            Modifier.padding(16.dp),
                            color = look.colors.quiet,
                        )
                    }
                    Rows(view.earbuds, onDevice)
                }
                Section("Phones and computers") { Rows(view.others, onDevice) }
            }
        }
        MainButton("Add a device", onAdd, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp), icon = Icons.Plus)
    }
}

@Composable
private fun Rows(lines: List<DeviceLine>, onDevice: (String) -> Unit) {
    lines.forEachIndexed { index, line ->
        if (index > 0) Hairline(inset = 84.dp)
        DeviceRow(line) { onDevice(line.id) }
    }
}

/** What a device's page shows. Every device's page has this shape; features add their sections later. */
data class DevicePageView(
    /** What kind of thing it is, above the card: "Phone", "Computer", "Earbuds". */
    val kind: String,
    val picture: PictureOf,
    val name: String,
    val live: String? = null,
    val detail: String? = null,
    /** Short facts: its system, when it joined. */
    val facts: List<String> = emptyList(),
    /** The one thing to do with it from here, if there is one ("Connect to this phone"). */
    val action: String? = null,
    /** What went wrong the last time the action was tried, and what to do about it. */
    val problem: String? = null,
    /** Something to know that isn't an error. */
    val note: String? = null,
    /** The way out: "Remove from your garden", or for this device "Leave your garden". */
    val remove: String? = null,
    /**
     * The phone or computer this page is about, when it is one in the garden: with it (and
     * [LocalDevicePages] provided) another device's page gets its tabs, and this device's own
     * page its sharing switches. Null for earbuds, whose page stays as it is.
     */
    val page: PageDevice? = null,
)

/**
 * A device's page on a phone. For another phone or computer ([DevicePageView.page], with
 * [LocalDevicePages] provided): its header card, a row of tabs under it, the tab below, and
 * Send to this Mac at the foot. Otherwise (earbuds, or no pages provided) the header card, the
 * one action, then [sections]. Back inside the page (a conversation, a folder, a photo) goes
 * through [navigation]: the app's Back should call [PageNavigation.back] while
 * [PageNavigation.canGoBack], and leave the page otherwise.
 */
@Composable
fun DevicePageScreen(
    view: DevicePageView,
    onBack: () -> Unit,
    onAction: () -> Unit,
    onRemove: () -> Unit,
    navigation: PageNavigation? = null,
    sections: @Composable ColumnScope.() -> Unit = {},
) {
    val pages = LocalDevicePages.current
    val page = view.page
    if (pages != null && page != null && !page.own) {
        TabbedPage(view, page, pages, navigation ?: rememberPageNavigation(page.id), onBack, onRemove, sections)
        return
    }
    Ground {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(Icons.Back, "Back to your garden", onBack)
            Say(view.kind, look.type.label, Modifier.weight(1f), color = look.colors.quiet, align = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.size(44.dp))
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Card {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Box(Modifier.size(width = 84.dp, height = 72.dp), contentAlignment = Alignment.Center) {
                            DevicePicture(view.picture, Modifier.size(width = 84.dp, height = 72.dp))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Say(view.name, look.type.name, Modifier.semantics { heading() })
                            if (view.live != null) Say(view.live, look.type.noteStrong, color = look.colors.accent)
                            if (view.detail != null) Say(view.detail, look.type.note, color = look.colors.quiet)
                        }
                    }
                    if (view.facts.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { view.facts.forEach { Chip(it) } }
                    }
                    if (view.problem != null) {
                        Say(view.problem, look.type.note, Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(look.colors.well).padding(14.dp))
                    }
                    if (view.action != null) MainButton(view.action, onAction)
                }
            }
            if (view.note != null) Note(Icons.Clock, view.note)
            sections()
            // This device's own page: what it shares with the garden, and who has looked.
            val sharing = LocalSharing.current
            if (page?.own == true && sharing != null) {
                SharedWithGarden(sharing, Wording.device(page.kind), page.kind, page.others.associate { it.id to it.name })
                WhoLooked(sharing, page.others.associate { it.id to it.name })
            }
            if (view.remove != null) {
                Spacer(Modifier.height(2.dp))
                PlainButton(view.remove, onRemove, color = look.colors.danger)
            }
        }
    }
}

/**
 * Where OpenGarden's privacy policy is published: the one place it is named, for the privacy
 * screen's link and the store listing. A placeholder until the policy has its own address.
 */
const val PRIVACY_POLICY_URL = "https://github.com/jeff4444/OpenGarden/blob/main/docs/PRIVACY.md"

/**
 * What OpenGarden does with what it knows: every kind of thing it can read, where that goes, and
 * how to take it back. [onPolicy] opens the full policy ([PRIVACY_POLICY_URL]) where it can be
 * opened. [helper] when the app can run its background helper (the phone's GitHub build), which
 * is the only part that touches a microphone.
 */
@Composable
fun PrivacyScreen(onBack: () -> Unit, onPolicy: (() -> Unit)? = null, helper: Boolean = false) {
    Ground {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            RoundButton(Icons.Back, "Back", onBack)
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Say("Privacy", look.type.heading, Modifier.semantics { heading() })
            PrivacyPoint("No servers, no accounts", "OpenGarden has no accounts, no analytics, no crash reports and no advertising. Nothing about you or your devices is collected, or sent to a server or anyone else.")
            PrivacyPoint("Only between your devices", "What one of your devices shows another goes straight to it, over your own Wi-Fi or Bluetooth, end-to-end encrypted with a key that only the devices in your garden hold.")
            PrivacyPoint("You choose what is shared", "You can switch any of it off at any time under Shared with your garden, on this phone’s page. A device you remove from your garden sees nothing more.")
            Section("What it can read, and why") {
                PrivacyRow(Icons.Messages, "Texts", "Read so your other devices can show your conversations, and sent from this phone when you send one from them. Each device asks once before it may send.", first = true)
                PrivacyRow(Icons.Contact, "Contacts", "Names, numbers, email addresses and photos, so your other devices can look people up and name who texted.")
                PrivacyRow(Icons.Photos, "Photos and videos", "Shown on your other devices, and copied when you save one there. Originals keep where they were taken, unless you turn that off under Photos.")
                PrivacyRow(Icons.Folder, "Files", "Browsed and copied by your other devices. Files they send you are saved on this phone.")
                PrivacyRow(Icons.Bell, "Notifications", "What shows on this phone, and what is playing, so your other devices can show them, dismiss them and reply.")
                PrivacyRow(Icons.Clipboard, "Clipboard", "What you copy, sent to your other devices so you can paste it there, if you share your clipboard.")
                PrivacyRow(Icons.PhoneScreen, "Screen", "Shown live on another of your devices, only after you say yes on this phone.")
                PrivacyRow(Icons.Camera, "Camera", "Reads the code when you add a device. If you share it, another of your devices can use it live, after you say yes on this phone. Nothing is recorded here.")
                PrivacyRow(
                    Icons.Sound,
                    "Microphone",
                    if (helper) "OpenGarden doesn’t record. With the background helper, your earbuds’ microphone can stand in for this phone’s, for the apps that record."
                    else "OpenGarden doesn’t use the microphone.",
                )
                PrivacyRow(Icons.Lock, "Earbuds", "The keys your AirPods gave this phone go to your other devices, so they can recognise and connect to them too.")
                PrivacyRow(Icons.Earbuds, "Heart rate", "If you allow it, heart rate measured by your earbuds is written to Health Connect on this phone. It isn’t sent anywhere, and nothing else is read from Health Connect.")
            }
            if (onPolicy != null) LinkButton("Read the full privacy policy", onPolicy)
        }
    }
}

/** One kind of thing OpenGarden can read, and why, in [PrivacyScreen]'s list. */
@Composable
private fun PrivacyRow(icon: ImageVector, title: String, text: String, first: Boolean = false) {
    if (!first) Hairline(inset = 16.dp)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, look.colors.quiet, 18.dp, Modifier.padding(top = 2.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say(title, look.type.bodyStrong)
            Say(text, look.type.small, color = look.colors.quiet)
        }
    }
}

@Composable
private fun PrivacyPoint(title: String, text: String) {
    Card {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Say(title, look.type.cardTitle)
            Say(text, look.type.body, color = look.colors.quiet)
        }
    }
}
