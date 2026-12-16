package io.greycode.vos.bridge.hw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HwProtocolTest {

    @Test
    fun roundTripJsonFrame() {
        val out = ByteArrayOutputStream()
        val payload = """{"state":"READY","mcc":"405","mnc":"872"}""".encodeToByteArray()
        HwProtocol.writeFrame(out, HwProtocol.CH_SIM, HwProtocol.OP_SIM_GET_STATE, HwProtocol.FLAG_REPLY, 42, payload)

        val bytes = out.toByteArray()
        assertEquals(HwProtocol.HEADER_BYTES + payload.size, bytes.size)

        val frame = HwProtocol.readFrame(ByteArrayInputStream(bytes))
        assertNotNull(frame)
        assertEquals(HwProtocol.CH_SIM, frame!!.channel)
        assertEquals(HwProtocol.OP_SIM_GET_STATE, frame.op)
        assertEquals(HwProtocol.FLAG_REPLY, frame.flags)
        assertEquals(42, frame.seq)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun cameraFrameHeaderMatchesNativeLayout() {
        val pixels = byteArrayOf(1, 2, 3, 4, 5, 6)
        val payload = HwProtocol.cameraFramePayload(
            cameraId = 1,
            width = 4,
            height = 2,
            stride = 4,
            format = HwProtocol.CAM_FMT_NV21,
            timestampNs = 123456789L,
            pixels = pixels,
        )
        assertEquals(32 + pixels.size, payload.size)
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, bb.int)
        assertEquals(4, bb.int)
        assertEquals(2, bb.int)
        assertEquals(4, bb.int)
        assertEquals(HwProtocol.CAM_FMT_NV21, bb.int)
        assertEquals(pixels.size, bb.int)
        assertEquals(123456789L, bb.long)
    }

    @Test
    fun gpggaChecksumIsValidNmea() {
        val nmea = GnssBridge.formatGpgga(35.6812, 139.7671, 35.0, 1_700_000_000_000L)
        assertTrue(nmea.startsWith("\$GPGGA,"))
        val star = nmea.indexOf('*')
        assertTrue(star > 1)
        var csum = 0
        for (i in 1 until star) csum = csum xor nmea[i].code
        assertEquals("%02X".format(csum and 0xFF), nmea.substring(star + 1))
    }

    @Test
    fun colorBarsNv21SizeMatchesResolution() {
        val buf = CameraBridge.generateColorBarsNv21(320, 240, 3)
        assertEquals(320 * 240 * 3 / 2, buf.size)
    }
}
