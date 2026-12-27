package io.greycode.vos.engine.rom

import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RangeDownloadTest {
    @get:Rule val tmp = TemporaryFolder()

    private val content = Random(1).nextBytes(1_000_003)
    private val total = content.size.toLong()

    private class Reply(private val code: Int, private val body: InputStream) : HttpURLConnection(URL("http://test/")) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getInputStream() = body
    }

    private fun range(from: Long, to: Long) =
        Reply(206, ByteArrayInputStream(content, from.toInt(), (to - from + 1).toInt()))

    private fun part() = File(tmp.root, "rom.part")

    @Test
    fun allRangesTogetherAreTheFile() = runBlocking {
        val part = part()
        assertTrue(RangeDownload(part, total, 1) { from, to -> range(from, to) }.run { })
        assertContentEquals(content, part.readBytes())
        assertFalse(RangeDownload.segFile(part).exists())
    }

    @Test
    fun aServerWithoutRangesLeavesNothingBehind() = runBlocking {
        val part = part()
        assertFalse(RangeDownload(part, total, 1) { _, _ -> Reply(200, ByteArrayInputStream(content)) }.run { })
        assertEquals(0, part.length())
        assertFalse(RangeDownload.segFile(part).exists())
    }

    @Test
    fun connectionsThatBreakOffAreContinued() = runBlocking {
        val part = part()
        // Every connection ends after 50,000 bytes, far more often than the limit for failures in a row
        val ok = RangeDownload(part, total, 1) { from, to -> range(from, minOf(to, from + 49_999)) }.run { }
        assertTrue(ok)
        assertContentEquals(content, part.readBytes())
    }

    @Test
    fun aStoppedDownloadResumesWhereEveryRangeLeftOff() = runBlocking {
        val part = part()
        val limit = 60_000L
        val served = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
        assertFailsWith<IOException> {
            // One connection for each range, then the network is gone
            RangeDownload(part, total, 1) { from, to ->
                if (to != 0L && served.putIfAbsent(to, true) != null) throw IOException("offline")
                range(from, minOf(to, from + limit - 1))
            }.run { }
        }
        val had = RangeDownload.bytesOnDisk(part, total)
        assertTrue(had in 1 until total, "$had bytes")

        val asked = ConcurrentLinkedQueue<Long>()
        assertTrue(RangeDownload(part, total, 1) { from, to -> asked += to - from + 1; range(from, to) }.run { })
        assertEquals(total - had, asked.sum())
        assertContentEquals(content, part.readBytes())
    }

    @Test
    fun aDamagedMarkStartsOver() = runBlocking {
        val part = part()
        part.writeBytes(ByteArray(content.size))
        RangeDownload.segFile(part).writeText("0 166667 166668\n166668 33")
        assertEquals(0, RangeDownload.bytesOnDisk(part, total))
        assertTrue(RangeDownload(part, total, 1) { from, to -> range(from, to) }.run { })
        assertContentEquals(content, part.readBytes())
    }

    @Test
    fun aServerThatSendsNothingEndsTheDownload() {
        assertFailsWith<IOException> {
            runBlocking { RangeDownload(part(), total, 1) { _, _ -> Reply(206, ByteArrayInputStream(ByteArray(0))) }.run { } }
        }
    }
}
