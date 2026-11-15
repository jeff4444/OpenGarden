package dev.opengarden.ui

import dev.opengarden.core.pages.Access
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Service
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class PageWordsTest {
    private val zone = ZoneId.of("Europe/London")
    private fun at(day: Int, hour: Int, minute: Int = 0, month: Int = 11, year: Int = 2026) =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()
    private val now = at(14, 14, 32)

    @Test
    fun sizesAsFinderSaysThem() {
        assertEquals("4 KB", PageWords.size(4_096))
        assertEquals("284 KB", PageWords.size(284_000))
        assertEquals("3.1 MB", PageWords.size(3_100_000))
        assertEquals("38.4 MB", PageWords.size(38_400_000))
        assertEquals("18 MB", PageWords.size(18_000_000))
        assertEquals("412 MB", PageWords.size(412_300_000))
        assertEquals("1.4 GB", PageWords.size(1_400_000_000))
        assertEquals("12 bytes", PageWords.size(12))
    }

    @Test
    fun disksInWholeAmounts() {
        assertEquals("92 GB free of 256 GB", PageWords.storage(92_400_000_000, 256_000_000_000))
        assertEquals("412 GB free of 1 TB", PageWords.storage(412_000_000_000, 1_000_000_000_000))
        assertEquals("210 GB free", PageWords.storage(210_000_000_000, null))
    }

    @Test
    fun battery() {
        assertEquals("78%, charging", PageWords.battery(78, true))
        assertEquals("100%, plugged in", PageWords.battery(100, true))
        assertEquals("41%", PageWords.battery(41, false))
        assertEquals("41%", PageWords.battery(41, null))
        assertEquals("Plugged in", PageWords.batteryState(100, true))
    }

    @Test
    fun lengthsAndCounts() {
        assertEquals("0:24", PageWords.length(24_000))
        assertEquals("1:12", PageWords.length(72_000))
        assertEquals("1:02:03", PageWords.length(3_723_000))
        assertEquals("2,431 photos and videos", PageWords.photos(2431))
        assertEquals("1,204 photos and videos, as of 14:05", PageWords.photos(1204, "14:05"))
        assertEquals("12 items", PageWords.items(12))
        assertEquals("1 item", PageWords.items(1))
    }

    @Test
    fun times() {
        assertEquals("Today, 09:12", PageWords.modified(at(14, 9, 12), now, zone))
        assertEquals("Yesterday", PageWords.modified(at(13, 18), now, zone))
        assertEquals("10 Nov", PageWords.modified(at(10, 8), now, zone))
        assertEquals("3 Nov 2025", PageWords.modified(at(3, 8, year = 2025), now, zone))
        assertEquals("14:31", PageWords.last(at(14, 14, 31), now, zone))
        assertEquals("Yesterday", PageWords.last(at(13, 20), now, zone))
        assertEquals("Tue", PageWords.last(at(10, 9), now, zone))
        assertEquals("1 Nov", PageWords.last(at(1, 9), now, zone))
        assertEquals("Today", PageWords.day(at(14, 9), now, zone))
        assertEquals("11 November", PageWords.day(at(11, 9), now, zone))
    }

    @Test
    fun whereADeviceIs() {
        assertEquals("Here · Wi-Fi", PageWords.where(true, Network.WIFI, null, now, zone))
        assertEquals("Here · Wi-Fi", PageWords.where(true, null, null, now, zone))
        assertEquals("Here · Ethernet", PageWords.where(true, Network.ETHERNET, null, now, zone))
        assertEquals("Away since 14:05", PageWords.where(false, null, at(14, 14, 5), now, zone))
        assertEquals("Away since yesterday", PageWords.where(false, null, at(13, 22), now, zone))
        assertEquals("Away since 9 Nov", PageWords.where(false, null, at(9, 22), now, zone))
        assertEquals("As it was at 14:05", PageWords.asItWas(at(14, 14, 5), now, zone))
        assertEquals("Joined 3 Nov", PageWords.joined(at(3, 9), now, zone))
        assertEquals("Joined today", PageWords.joined(at(14, 9), now, zone))
    }

    @Test
    fun messagesNameTheirService() {
        assertEquals("Texts on Pixel 10 Pro", PageWords.messagesOn(setOf(Service.SMS), "Pixel 10 Pro"))
        assertEquals("iMessage on Jeff’s MacBook Pro", PageWords.messagesOn(setOf(Service.IMESSAGE), "Jeff’s MacBook Pro"))
        assertEquals("Texts · sent and received by Pixel 10 Pro", PageWords.thread(Service.SMS, "Pixel 10 Pro"))
        assertEquals("RCS chat · sent and received by Pixel 10 Pro", PageWords.thread(Service.RCS, "Pixel 10 Pro"))
        assertEquals("iMessage · through Jeff’s MacBook Pro", PageWords.thread(Service.IMESSAGE, "Jeff’s MacBook Pro"))
        assertEquals("Text message", PageWords.box(Service.SMS))
        assertEquals("SD", PageWords.initials("Smile Dental"))
        assertEquals("M", PageWords.initials("Mum"))
        assertEquals("+", PageWords.initials("+44 7700 900123"))
    }

    @Test
    fun movingThings() {
        assertEquals("3 photos", PageWords.things(listOf("a.jpg", "b.HEIC", "c.mp4")))
        assertEquals("2 files", PageWords.things(listOf("a.jpg", "b.pdf")))
        assertEquals("boarding-pass.pdf", PageWords.things(listOf("boarding-pass.pdf")))
        assertEquals("Drop to copy 2 files to Download on Pixel 10 Pro", PageWords.dropPill(2, "Download", "Pixel 10 Pro", away = false))
        assertEquals("Drop photos here to put them in Pixel 10 Pro’s gallery", PageWords.photoZone("Pixel 10 Pro", away = false))
        assertEquals("Drop photos here; they go to Pixel 6a when it’s back", PageWords.photoZone("Pixel 6a", away = true))
        assertEquals("Getting photos from Pixel 10 Pro", PageWords.getting(Category.PHOTOS, "Pixel 10 Pro"))
        assertEquals(
            "Jeff’s MacBook Pro opened Photos, 14:02",
            PageWords.looked(Access("x", Category.PHOTOS, at(14, 14, 2)), "Jeff’s MacBook Pro", now, zone),
        )
    }
}
