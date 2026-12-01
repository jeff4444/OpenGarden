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

package dev.opengarden.app.consent

import androidx.compose.ui.graphics.vector.ImageVector
import dev.opengarden.core.pages.Category
import dev.opengarden.ui.Icons
import me.kavishdevar.librepods.BuildConfig

/**
 * What the person is told before Android is asked for something private: what OpenGarden reads,
 * where it goes, and how to take it back. Shown by [DisclosureScreen] in the normal flow, before
 * the system's own question or settings page, and only a tap on Continue goes on (Google Play's
 * "prominent disclosure", and simply what anyone should be told first). Every way the app asks
 * goes through one of these: a device asking from afar, the setup, the switches.
 */
enum class Disclosure(
    val title: String,
    /** What is read, and what the other devices can do with it. */
    val reads: String,
    /** What Android (or Health Connect) asks next, when it does. */
    val next: String,
) {
    TEXTS(
        "Share your texts with your garden?",
        "Your texts and picture messages: who each conversation is with and what was said. Your other devices can show them, and send texts from this phone as if you typed them here. Each device asks you once before it can send.",
        "Next, Android asks. Tap Allow.",
    ),
    CONTACTS(
        "Share your contacts with your garden?",
        "Your contacts: names, numbers, email addresses and photos, so your other devices can look people up and show who texted.",
        "Next, Android asks. Tap Allow.",
    ),
    PHOTOS(
        "Share your photos with your garden?",
        "Your photos and videos, and their albums. A photo your other devices save is the original, which keeps where it was taken. You can leave that out, under Photos on this phone’s page.",
        "Next, Android asks. Choose Allow all.",
    ),

    /**
     * Files. The full build reads all of shared storage (All files access); the Play build only
     * the folders the person picks, which is being built apart from this: its flow calls this
     * kind before the folder picker.
     */
    FILES(
        "Share your files with your garden?",
        if (BuildConfig.PLAY) "The folders you choose to share, and the files in them. Your other devices can browse and copy them, and send files here."
        else "The files in this phone’s storage: Download, Documents, pictures and the rest. Your other devices can browse and copy them, and send files here.",
        if (BuildConfig.PLAY) "Next, choose a folder to share." else "Next, Android opens a page. Turn on Allow access to manage all files.",
    ),
    NOTIFICATIONS(
        "Share your notifications with your garden?",
        "The notifications on this phone: which app, what they say, and their buttons. Your other devices can show them, dismiss them and reply.",
        "Next, Android opens a page. Turn on Allow notification access.",
    ),

    /** What is playing, on the overview: Android gives it only with notification access. */
    PLAYING(
        "Show what’s playing on your other devices?",
        "What is playing on this phone: the song or video, which app, and where it plays, so your other devices can show and control it. Android gives this only with notification access, which reads notifications too; OpenGarden shares those only if you share Notifications.",
        "Next, Android opens a page. Turn on Allow notification access.",
    ),
    CAMERA(
        "Share this phone’s camera with your garden?",
        "What the camera sees, live, while one of your devices uses it, and the photos you take from there. You’re asked on this phone before a device can use it, and nothing is recorded here.",
        "If Android asks next, tap Allow.",
    ),
    HEART_RATE(
        "Save your heart rate to Health Connect?",
        "Your heart rate, as your earbuds measure it, written to Health Connect on this phone so your health and fitness apps can use it. Nothing else is read from Health Connect.",
        "Next, Health Connect asks. Allow Heart rate.",
    ),
    ;

    /** Where it goes. */
    val goes: String
        get() = when (this) {
            HEART_RATE -> "It stays on this phone. OpenGarden doesn’t send it to your other devices, a server or anyone else."
            else -> "Only to your own devices in your garden, sent straight to them and end-to-end encrypted. Never to a server, and never to anyone else."
        }

    /** How to take it back. */
    val takeBack: String
        get() = when (this) {
            HEART_RATE -> "Turn it off at any time on the heart rate page, or in Health Connect."
            PLAYING -> "Take notification access back at any time in Android’s settings."
            else -> "Switch it off at any time under Shared with your garden, on this phone’s page."
        }

    val icon: ImageVector
        get() = when (this) {
            TEXTS -> Icons.Messages
            CONTACTS -> Icons.Contact
            PHOTOS -> Icons.Photos
            FILES -> Icons.Folder
            NOTIFICATIONS -> Icons.Bell
            PLAYING -> Icons.Play
            CAMERA -> Icons.Camera
            HEART_RATE -> Icons.Earbuds
        }

    companion object {
        /** What a device page's category reads: the overview's is what is playing. */
        fun of(category: Category): Disclosure = when (category) {
            Category.MESSAGES -> TEXTS
            Category.CONTACTS -> CONTACTS
            Category.PHOTOS -> PHOTOS
            Category.FILES -> FILES
            Category.NOTIFICATIONS -> NOTIFICATIONS
            Category.OVERVIEW -> PLAYING
        }
    }
}
