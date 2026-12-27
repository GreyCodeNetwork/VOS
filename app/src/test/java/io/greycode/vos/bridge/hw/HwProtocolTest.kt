package io.greycode.vos.bridge.hw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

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
        val buf = VirtualCamera.generateColorBarsNv21(320, 240, 3)
        assertEquals(320 * 240 * 3 / 2, buf.size)
    }
}
