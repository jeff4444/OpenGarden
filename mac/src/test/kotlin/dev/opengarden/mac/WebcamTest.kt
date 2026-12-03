package dev.opengarden.mac

import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Output
import dev.opengarden.ui.FakeCameraLive
import dev.opengarden.ui.FakeLive
import dev.opengarden.ui.FakeDevicePages.Role
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** OpenGarden Camera's phone runs only while an app reads the camera, at the size the app chose. */
class WebcamTest {
    private val folder = createTempDirectory("webcam").toFile()
    private val roles = mapOf("mac" to Role.MACBOOK, "pro" to Role.PIXEL_10_PRO)

    @AfterTest
    fun tidy() {
        folder.deleteRecursively()
    }

    private fun live() = FakeCameraLive(FakeLive(roles, Role.MACBOOK), roles, Role.MACBOOK, camera = true)

    private fun readers(count: Int, width: Int? = null, height: Int? = null) = buildJsonObject {
        put("count", count)
        if (width != null) put("width", width)
        if (height != null) put("height", height)
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!check()) {
            check(System.currentTimeMillis() < until) { "never: $what" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `the phone's camera runs only while an app reads OpenGarden Camera`() {
        val live = live()
        val webcam = MacWebcam(live, null, File(folder, "webcam.txt"), null)
        webcam.use("pro", "0")
        Thread.sleep(200)
        assertTrue(live.sessions.isEmpty(), "nothing runs while no app reads it")

        webcam.heard(readers(1, 1920, 1080))
        eventually("FaceTime opening it starts the phone") { live.sessions.size == 1 }
        val session = live.sessions.single()
        assertEquals("pro", session.peer)
        assertEquals(Kind.CAMERA, session.kind)
        assertEquals(Output.WEBCAM, session.output)
        assertEquals("0", session.request.camera)
        assertEquals(Format(1920, 1080, 30), session.request.video?.exact)
        assertEquals(null, session.request.audio)

        webcam.heard(readers(1, 1280, 720))
        eventually("another size asks the phone for exactly that") { live.sessions.singleOrNull()?.request?.video?.exact == Format(1280, 720, 30) }

        webcam.heard(readers(0))
        eventually("the last app closing it stops the phone") { live.sessions.isEmpty() }
    }

    @Test
    fun `when the phone's camera stops it says why under the switch, until it runs again`() {
        val live = live()
        val webcam = MacWebcam(live, null, File(folder, "webcam.txt"), null)
        webcam.use("pro")
        webcam.heard(readers(1, 1280, 720))
        eventually("it runs") { live.sessions.size == 1 }
        assertNull(webcam.problem)
        live.endThere(live.sessions.single().id, cameraRefused("this Mac"))
        eventually("the end is heard") { webcam.problem != null }
        assertEquals("OpenGarden Camera on this Mac wouldn't take the picture. Restarting this Mac usually fixes it.", webcam.problem)
        assertEquals("pro", webcam.device, "the choice stays: the next app to open the camera tries again")

        webcam.heard(readers(1, 1920, 1080))
        eventually("it runs again") { live.sessions.size == 1 && webcam.problem == null }
        webcam.use(null)
        assertNull(webcam.problem)
    }

    @Test
    fun `switched off, it stops, and the choice is kept`() {
        val live = live()
        val webcam = MacWebcam(live, null, File(folder, "webcam.txt"), null)
        webcam.use("pro")
        webcam.heard(readers(2, 1280, 720))
        eventually("it runs") { live.sessions.size == 1 }
        webcam.use(null)
        eventually("switched off, it stops") { live.sessions.isEmpty() }

        webcam.use("pro", "1")
        val again = MacWebcam(live, null, File(folder, "webcam.txt"), null)
        assertEquals("pro", again.device)
        assertEquals("1", again.camera)
    }
}
