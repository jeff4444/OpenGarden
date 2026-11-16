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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.opengarden.core.pages.Category

/** Each device's place in its page (its tab, its open folder), kept while the app runs. */
private val navigations = HashMap<String, PageNavigation>()

/** Where [device]'s page is: the same as when it was last left, while the app runs. */
@Composable
fun rememberPageNavigation(device: String): PageNavigation = remember(device) { pageNavigation(device) }

/** The same, outside a screen: for an app that opens a page on a tab (a notification), and for snapshots. */
fun pageNavigation(device: String): PageNavigation = synchronized(navigations) { navigations.getOrPut(device) { PageNavigation() } }

/**
 * A device's page as a computer (or a tablet) shows it: its side panel, and the chosen tab
 * beside it. A narrow window folds the side panel into a header above the tab. [sections] are
 * the settings the device has today, which the Overview shows after its cards; [remove] is the
 * way out at its foot. Earbuds keep their own pages and never come here.
 */
@Composable
fun DevicePagePane(
    device: PageDevice,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    navigation: PageNavigation = rememberPageNavigation(device.id),
    remove: String? = if (device.own) "Leave your garden" else "Remove from your garden",
    sections: @Composable ColumnScope.() -> Unit = {},
) {
    val pages = LocalDevicePages.current
    if (pages == null) {
        // An app that hasn't given the screens the garden's pages: what the garden itself knows.
        Column(modifier.padding(start = 32.dp, end = 32.dp, top = 28.dp, bottom = 24.dp)) {
            PaneHead(device.name, device.about)
            Column(Modifier.padding(top = 18.dp)) { sections() }
        }
        return
    }
    val model = rememberDevicePage(pages, device)
    DevicePagePane(model, navigation, onRemove, modifier, remove, sections)
}

/** The same, for a [model] the caller holds. */
@Composable
fun DevicePagePane(
    model: DevicePageModel,
    nav: PageNavigation,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    remove: String? = if (model.device.own) "Leave your garden" else "Remove from your garden",
    sections: @Composable ColumnScope.() -> Unit = {},
) {
    val host = LocalPageHost.current
    // A tab that has gone (switched off on the device) leaves the page on its Overview.
    if (nav.tab !in model.tabs && model.catalogue != null) nav.open(Category.OVERVIEW)
    var said by remember(model.id) { mutableStateOf<String?>(null) }
    val send = { host?.pick { model.send(it) }; Unit }
    val ring = { model.ring { said = it } }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val folded = maxWidth < 900.dp
        val sideDrop = if (model.takesFiles && host != null) host.dropTarget(hover = { nav.hovering = it }, drop = { nav.hovering = null; model.send(it) }) else Modifier
        if (!folded) {
            Row(Modifier.fillMaxSize()) {
                Column(sideDrop.width(300.dp).fillMaxHeight()) {
                    SidePanel(model, nav, send, ring, Modifier.weight(1f))
                    said?.let { Say(it, look.type.tiny, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp), color = look.colors.quiet) }
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(look.colors.hairline))
                Content(model, nav, compact = false, remove, onRemove, sections, Modifier.weight(1f))
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                FoldedHead(model, nav, send, ring, sideDrop.padding(start = 24.dp, end = 24.dp, top = 20.dp))
                Content(model, nav, compact = false, remove, onRemove, sections, Modifier.weight(1f), tight = true)
                TransferTray(model, Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp))
            }
        }
        if (nav.viewing != null) PhotoViewer(model, nav, compact = false)
    }
}

/** The chosen tab, with the room the drawings give it. */
@Composable
private fun Content(
    model: DevicePageModel,
    nav: PageNavigation,
    compact: Boolean,
    remove: String?,
    onRemove: () -> Unit,
    sections: @Composable ColumnScope.() -> Unit,
    modifier: Modifier,
    tight: Boolean = false,
) {
    val host = LocalPageHost.current
    val padding = when {
        nav.tab == Category.MESSAGES && !nav.pairing -> PaddingValues(20.dp)
        tight -> PaddingValues(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 20.dp)
        nav.tab == Category.FILES -> PaddingValues(start = 32.dp, end = 32.dp, top = 24.dp, bottom = 24.dp)
        else -> PaddingValues(start = 32.dp, end = 32.dp, top = 28.dp, bottom = 24.dp)
    }
    // Files and Photos take drops where they say; the other tabs anywhere on them.
    val ownDrops = !nav.camera && (nav.tab == Category.FILES || nav.tab == Category.PHOTOS)
    val drop = if (!ownDrops && model.takesFiles && host != null) host.dropTarget(hover = { nav.hovering = it }, drop = { nav.hovering = null; model.send(it) }) else Modifier
    Box(modifier.fillMaxHeight().then(drop).padding(padding)) {
        if (nav.camera) CameraTab(model, nav, compact) else when (nav.tab) {
            Category.OVERVIEW -> OverviewTab(model, compact, remove, onRemove, sections)
            Category.FILES -> FilesTab(model, nav, compact)
            Category.PHOTOS -> PhotosTab(model, nav, compact)
            Category.MESSAGES -> MessagesTab(model, nav, compact)
            Category.CONTACTS -> ContactsTab(model, nav, compact)
            Category.NOTIFICATIONS -> NotificationsTab(model, compact)
        }
        val dropping = nav.hovering
        if (dropping != null && !ownDrops) {
            DropPill(PageWords.dropPill(dropping, null, model.name, !model.device.here), Modifier.align(Alignment.BottomCenter))
        }
    }
}
