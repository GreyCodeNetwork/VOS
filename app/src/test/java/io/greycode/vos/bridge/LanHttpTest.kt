package io.greycode.vos.bridge

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LanHttpTest {
    private val tok = "0123456789abcdef0123456789abcdef"

    private fun expectStatus(expected: Int, block: () -> Unit) {
        try {
            block()
            fail("Expected HTTP $expected")
        } catch (e: LanHttp.HttpError) {
            assertEquals(expected, e.status)
        }
    }

    @Test fun parsesAuthorizedPageRequest() {
        val raw = "GET /?token=$tok HTTP/1.1\r\nHost: 192.168.1.5:8080\r\n\r\nBODY"
        val inp = ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1))
        val head = LanHttp.readHead(inp)
        val route = LanHttp.parse(head, tok)
        assertEquals(LanHttp.Route.Page, route)
        assertEquals("BODY", inp.readBytes().toString(Charsets.ISO_8859_1))
    }

    @Test fun rejectsBadTokenAndUnknownPath() {
        expectStatus(403) { LanHttp.parse(LanHttp.parseHead("GET /?token=wrong HTTP/1.1\r\n\r\n"), tok) }
        expectStatus(403) { LanHttp.parse(LanHttp.parseHead("GET / HTTP/1.1\r\n\r\n"), tok) }
        expectStatus(404) { LanHttp.parse(LanHttp.parseHead("GET /secret?token=$tok HTTP/1.1\r\n\r\n"), tok) }
        expectStatus(405) { LanHttp.parse(LanHttp.parseHead("DELETE /?token=$tok HTTP/1.1\r\n\r\n"), tok) }
    }

    @Test fun parsesAuthorizedUploadAndValidatesHeaders() {
        val raw = "POST /upload?name=my%20app.apk HTTP/1.1\r\n" +
            "X-Token: $tok\r\nContent-Length: 1024\r\n\r\n"
        val route = LanHttp.parse(LanHttp.parseHead(raw), tok)
        assertEquals(LanHttp.Route.Upload("my app.apk", 1024L), route)

        val missingLen = "POST /upload?name=a.apk HTTP/1.1\r\nX-Token: $tok\r\n\r\n"
        expectStatus(411) { LanHttp.parse(LanHttp.parseHead(missingLen), tok) }

        val chunked = "POST /upload?name=a.apk HTTP/1.1\r\nX-Token: $tok\r\nTransfer-Encoding: chunked\r\nContent-Length: 10\r\n\r\n"
        expectStatus(411) { LanHttp.parse(LanHttp.parseHead(chunked), tok) }

        val tooBig = "POST /upload?name=a.apk HTTP/1.1\r\nX-Token: $tok\r\nContent-Length: ${LanHttp.MAX_UPLOAD_BYTES + 1}\r\n\r\n"
        expectStatus(413) { LanHttp.parse(LanHttp.parseHead(tooBig), tok) }

        val empty = "POST /upload?name=a.apk HTTP/1.1\r\nX-Token: $tok\r\nContent-Length: 0\r\n\r\n"
        expectStatus(400) { LanHttp.parse(LanHttp.parseHead(empty), tok) }
    }

    @Test fun sanitizesFileNamesAndRejectsTraversal() {
        assertEquals("app.apk", LanHttp.sanitizeFileName("app.apk"))
        assertEquals("app.apk", LanHttp.sanitizeFileName("../../evil/app.apk"))
        assertEquals("app.apk", LanHttp.sanitizeFileName("C:\\temp\\app.apk"))
        assertEquals("my_file.zip", LanHttp.sanitizeFileName("my:file.zip"))
        assertNull(LanHttp.sanitizeFileName(""))
        assertNull(LanHttp.sanitizeFileName(".."))
        assertNull(LanHttp.sanitizeFileName("a..b.apk"))
    }

    @Test fun ranksInterfacesAndSkipsVirtualOnes() {
        assertTrue(LanHttp.interfaceRank("wlan0") < LanHttp.interfaceRank("swlan0"))
        assertTrue(LanHttp.interfaceRank("swlan0") < LanHttp.interfaceRank("rndis0"))
        assertTrue(LanHttp.interfaceRank("eth0") < LanHttp.interfaceRank("br0"))
        assertTrue(LanHttp.shouldSkipInterface("tun0"))
        assertTrue(LanHttp.shouldSkipInterface("rmnet_data0"))
        assertTrue(LanHttp.shouldSkipInterface("lo"))
        assertTrue(!LanHttp.shouldSkipInterface("wlan0"))
    }
}
