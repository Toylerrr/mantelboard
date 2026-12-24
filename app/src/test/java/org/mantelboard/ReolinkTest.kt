package org.mantelboard

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.PositionHolder
import androidx.media3.test.utils.FakeExtractorOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mantelboard.data.Baichuan
import org.mantelboard.data.BaichuanLogin
import org.mantelboard.data.Cameras
import org.mantelboard.data.HomeAssistant
import org.mantelboard.data.Quality
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.CameraType
import org.mantelboard.model.Via
import org.mantelboard.ui.ReolinkExtractor
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Reolink's own protocol, and the choice between it and the web access. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ReolinkTest {
    private val home = FakeHome()
    private val jpeg = byteArrayOf(-1, -40, -1, -32) + ByteArray(5000) { it.toByte() }
    private val device = FakeReolink(jpeg, listOf(byteArrayOf(1, 2, 3), byteArrayOf(4)))
    private val ha = HomeAssistant(CoroutineScope(Dispatchers.IO))
    private val cameras = Cameras(ha, device.port)
    private val cam = CameraConfig("c", type = CameraType.REOLINK, host = home.host, channel = 1, username = "admin", password = "cam-pass")

    @After fun close() {
        device.close()
        home.close()
    }

    private fun picture(c: CameraConfig) = runBlocking { cameras.picture(c) }

    @Test fun `pictures come over the own protocol when the web access has none`() {
        picture(cam)
        assertEquals("web access comes first", 0, device.signIns)
        home.noPictures = true
        repeat(3) { assertArrayEquals(jpeg, picture(cam)) }
        assertTrue(cameras.usesOwnProtocol(cam))
        assertArrayEquals("a large picture if there is no small one", jpeg, picture(cam.copy(channel = 2)))
        assertEquals(listOf("picture 0 sub", "picture 0 sub", "picture 0 sub", "picture 1 sub", "picture 1 main"), device.seen)
        assertTrue("connections are kept", device.signIns <= 2)
    }

    @Test fun `each way can be chosen, and works without the other`() {
        assertArrayEquals(jpeg, picture(cam.copy(via = Via.REOLINK)))
        assertArrayEquals("web access is off", jpeg, picture(cam.copy(host = "127.0.0.1:1")))
        home.noPictures = true
        val seen = device.seen.size
        assertEquals("The camera answered: get config failed", runCatching { picture(cam.copy(via = Via.WEB)) }.exceptionOrNull()!!.message)
        assertEquals(seen, device.seen.size)
        runBlocking {
            assertEquals(listOf(true, true, false, false), cameras.live(cam).map { it is Cameras.Live.Address })
            assertEquals(2, cameras.live(cam.copy(via = Via.WEB)).size)
        }
    }

    @Test fun `a failing camera does not use up the sign-ins`() {
        home.noPictures = true
        repeat(5) { runCatching { picture(cam.copy(via = Via.WEB)) } }
        assertEquals(1, home.signIns)
    }

    @Test fun `a device without room for a sign-in is left alone`() {
        home.full = true
        repeat(3) { assertTrue("too many sign-ins" in runCatching { picture(cam.copy(via = Via.WEB)) }.exceptionOrNull()!!.message!!) }
        assertEquals(1, home.signIns)
        assertArrayEquals(jpeg, picture(cam))
    }

    @Test fun `a wrong password is tried once`() {
        val wrong = cam.copy(password = "no")
        repeat(3) { runCatching { picture(wrong) } }
        assertEquals(0, device.signIns)
        repeat(3) { assertTrue("password" in runCatching { picture(wrong.copy(via = Via.REOLINK)) }.exceptionOrNull()!!.message!!) }
        assertEquals(1, device.signIns)
    }

    @Test fun `video arrives and is stopped`() {
        Baichuan.open(BaichuanLogin("127.0.0.1", "admin", "cam-pass", device.port)).use {
            it.startVideo(0, Quality.SUB)
            assertArrayEquals(byteArrayOf(1, 2, 3), it.nextVideo(5))
            assertArrayEquals(byteArrayOf(4), it.nextVideo(5))
        }
        val end = System.nanoTime() + 3_000_000_000
        while ("stop" !in device.seen && System.nanoTime() < end) Thread.sleep(10)
        assertEquals(listOf("video 0 subStream", "stop"), device.seen)
    }

    @Test fun `the camera's container is unpacked`() {
        fun number(n: Int) = ByteArray(4) { (n shr (8 * it)).toByte() }
        fun frame(name: String, micros: Int, data: ByteArray) = "${name}H264".toByteArray() + number(data.size) + number(8) + number(micros) + number(0) + ByteArray(8) + data + ByteArray((8 - data.size % 8) % 8)
        fun nal(vararg b: Int) = byteArrayOf(0, 0, 0, 1) + ByteArray(b.size) { b[it].toByte() }
        // 640 by 360, from x264.
        val key = nal(0x67, 0x42, 0xC0, 0x1E, 0xD9, 0x00, 0xA0, 0x2F, 0xF9, 0x70, 0x11, 0x00, 0x00, 0x03, 0x00, 0x01, 0x00, 0x00, 0x03, 0x00, 0x1E, 0x0F, 0x16, 0x2E, 0x48) + nal(0x68, 0xCB, 0x83, 0xCB, 0x20) + nal(0x65, 0x88, 0x84, 1, 2, 3)
        val next = nal(0x41, 0x9A, 0x24, 4, 5)
        val stream = "1001".toByteArray() + ByteArray(28) + "junk".toByteArray() + frame("01dc", 5, next) +
            frame("00dc", 1_000_000, key) + frame("10dc", 1_010_000, key) + (1..20).fold(ByteArray(0)) { all, i -> all + frame("01dc", 1_000_000 + i * 50_000, next) } +
            frame("01dc", 900_000_000, next) + frame("01dc", 900_050_000, next)
        var at = 0
        val reader = DataReader { b, o, n -> if (at == stream.size) C.RESULT_END_OF_INPUT else minOf(n, 7, stream.size - at).also { stream.copyInto(b, o, at, at + it); at += it } }
        val input = DefaultExtractorInput(reader, 0, C.LENGTH_UNSET.toLong())
        val output = FakeExtractorOutput()
        val extractor = ReolinkExtractor(sound = true).apply { init(output) }
        while (extractor.read(input, PositionHolder()) == Extractor.RESULT_CONTINUE) continue
        val track = output.trackOutputs.valueAt(0)
        assertEquals(1, output.numberOfTracks)
        assertEquals(MimeTypes.VIDEO_H264 to 640, track.lastFormat!!.run { sampleMimeType to width })
        // The last frame is still open, and the other lens is left out.
        assertEquals((0..20).map { it * 50_000L } + 1_040_000L, (0 until track.sampleCount).map(track::getSampleTimeUs))
        assertTrue(track.getSampleFlags(0) and C.BUFFER_FLAG_KEY_FRAME != 0)
    }
}
