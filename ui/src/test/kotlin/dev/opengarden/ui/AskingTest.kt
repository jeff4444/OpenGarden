package dev.opengarden.ui

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.pages.Category
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A device asks the way it really does: a phone with a notification, a Mac with macOS's question or System Settings. */
class AskingTest {
    @Test
    fun aPhoneAsksWithANotification() {
        val asking = asking(DeviceKind.PHONE, Category.PHOTOS, "Pixel 6a", "photos", "the phone")
        assertTrue(asking.steps.first().contains("notification"))
    }

    @Test
    fun aMacAsksWithMacOSsQuestionNotANotification() {
        for (category in listOf(Category.FILES, Category.PHOTOS, Category.CONTACTS)) {
            val asking = asking(DeviceKind.MAC, category, "Jeff’s MacBook Pro", category.name.lowercase(), "the Mac")
            val said = asking.lead + asking.asked + asking.steps.joinToString()
            assertFalse(said.contains("notification"), "a Mac shows no notification for $category")
            assertTrue(asking.steps.first().startsWith("macOS asks on Jeff’s MacBook Pro"))
        }
    }

    @Test
    fun aMacsMessagesNeedFullDiskAccessInSystemSettings() {
        val asking = asking(DeviceKind.MAC, Category.MESSAGES, "Jeff’s MacBook Pro", "messages", "the Mac")
        assertTrue(asking.lead.contains("Full Disk Access"))
        assertTrue(asking.steps.any { it.contains("Turn on OpenGarden") })
    }
}
